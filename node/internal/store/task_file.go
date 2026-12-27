package store

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

// taskFileReader is a test seam for injecting read failures at a precise
// offset; production always reads the opened task file directly.
var taskFileReader = func(f *os.File) io.Reader { return f }

func loadTaskFile(path, workerID string) (st *taskState, truncated bool, err error) {
	f, err := os.OpenFile(path, os.O_RDWR|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, false, fmt.Errorf("open task file %s: %w", filepath.Base(path), err)
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return nil, false, fmt.Errorf("task file %s is not a regular file", filepath.Base(path))
	}
	if info.Mode().Perm()&0o077 != 0 {
		return nil, false, fmt.Errorf("task file %s must not be accessible by group/other", filepath.Base(path))
	}
	reader := bufio.NewReaderSize(taskFileReader(f), 64<<10)
	var offset, validOffset int64
	lineNo := 0
	var state *taskState
	truncated = false
	for {
		raw, readErr := reader.ReadBytes('\n')
		if readErr != nil && !errors.Is(readErr, io.EOF) {
			return nil, false, fmt.Errorf("read task file %s: %w", filepath.Base(path), readErr)
		}
		if len(raw) > 0 {
			if raw[len(raw)-1] != '\n' {
				// Final unterminated bytes are an uncommitted torn append.
				truncated = true
				break
			}
			lineNo++
			line := raw[:len(raw)-1]
			if len(line) > maxTaskLineBytes {
				return nil, false, fmt.Errorf("task %s line %d is too large", workerID, lineNo)
			}
			env, verr := validateTaskEnvelope(line)
			if verr != nil {
				return nil, false, fmt.Errorf("task %s line %d: %w", workerID, lineNo, verr)
			}
			if lineNo == 1 {
				if env.Kind != "snapshot" || env.Seq < 1 {
					return nil, false, fmt.Errorf("task %s must start with a snapshot", workerID)
				}
				var snap taskSnapshot
				if err := strictDecode(env.Payload, &snap); err != nil {
					return nil, false, fmt.Errorf("task %s snapshot: %w", workerID, err)
				}
				state, err = taskStateFromSnapshot(snap, path, env.Seq)
				if err != nil {
					return nil, false, fmt.Errorf("task %s snapshot: %w", workerID, err)
				}
				if state.rec.ID != workerID {
					return nil, false, fmt.Errorf("task %s snapshot worker id %q does not match filename", workerID, state.rec.ID)
				}
			} else {
				if env.Kind != "batch" || env.Seq != state.seq+1 {
					return nil, false, fmt.Errorf("task %s line %d: sequence gap or misplaced snapshot", workerID, lineNo)
				}
				var batch taskBatch
				if err := strictDecode(env.Payload, &batch); err != nil {
					return nil, false, fmt.Errorf("task %s line %d batch: %w", workerID, lineNo, err)
				}
				if err := applyTaskOps(state, batch.Ops); err != nil {
					return nil, false, fmt.Errorf("task %s line %d op: %w", workerID, lineNo, err)
				}
				state.seq = env.Seq
			}
			offset += int64(len(raw))
			validOffset = offset
		}
		if readErr != nil {
			break
		}
	}
	if state == nil {
		return nil, false, fmt.Errorf("task file %s is empty or has no committed snapshot", workerID)
	}
	if truncated {
		if err := f.Truncate(validOffset); err != nil {
			return nil, false, fmt.Errorf("truncate torn tail in %s: %w", filepath.Base(path), err)
		}
		if err := f.Sync(); err != nil {
			return nil, false, fmt.Errorf("fsync truncated tail in %s: %w", filepath.Base(path), err)
		}
		if info, statErr := f.Stat(); statErr == nil {
			state.fileSize = info.Size()
		}
	} else {
		state.fileSize = validOffset
	}
	state.path = path
	return state, truncated, nil
}

func appendTaskLine(path string, line []byte) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND|syscall.O_NOFOLLOW, taskFileMode)
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return errors.New("task file is not a regular file")
	}
	n, err := f.Write(line)
	if err != nil {
		return err
	}
	if n != len(line) {
		return io.ErrShortWrite
	}
	return f.Sync()
}

func (s *Store) hook(stage string) error {
	if s.testHook != nil {
		return s.testHook(stage)
	}
	return nil
}

// commitTaskOpsLocked atomically appends one batch, fsyncs, then replaces the
// in-memory task state and idempotency index. Caller holds s.mu.
func (s *Store) commitTaskOpsLocked(st *taskState, ops []taskOp, compact bool) error {
	if s.failed != nil {
		return s.failed
	}
	next := copyTaskState(st)
	next.seq++
	next.batches++
	if err := applyTaskOps(next, ops); err != nil {
		return err
	}
	ts := nowUTC()
	line, err := marshalBatchLine(next, ops, ts)
	if err != nil {
		return err
	}
	if err := s.hook("before_append"); err != nil {
		return err
	}
	if err := appendTaskLine(st.path, line); err != nil {
		s.failed = fmt.Errorf("append task %s: %w", st.rec.ID, err)
		return s.failed
	}
	if err := s.hook("after_append"); err != nil {
		s.failed = fmt.Errorf("task hook after_append: %w", err)
		return s.failed
	}
	next.fileSize = st.fileSize + int64(len(line))
	next.path = st.path
	// Update idempotency index only after the durable append.
	for _, it := range next.idempotency {
		if _, exists := s.idem[it.RequestID]; !exists {
			s.idem[it.RequestID] = idemEntry{rec: taskIdemToModel(it), workerID: next.rec.ID}
		}
	}
	*st = *next
	if compact || st.batches >= compactBatchLimit || st.fileSize >= compactBytesMin && st.fileSize >= 2*int64(snapshotEstimate(st)) {
		if err := s.compactTaskLocked(st); err != nil {
			s.AddLog("warning", "store", "compact task "+st.rec.ID+" failed")
		}
	}
	return nil
}

func snapshotEstimate(st *taskState) int {
	raw, err := json.Marshal(taskSnapshotFromState(st, ""))
	if err != nil {
		return compactBytesMin
	}
	return len(raw)
}

func taskIdemToModel(it taskIdempotency) model.IdempotencyRecord {
	return model.IdempotencyRecord{
		RequestID: it.RequestID, Action: it.Action, RequestHash: it.RequestHash,
		StatusCode: it.StatusCode, Response: []byte(it.Response), Completed: it.StatusCode > 0,
	}
}

func taskIdemFromModel(rec model.IdempotencyRecord, ts string) taskIdempotency {
	return taskIdempotency{
		RequestID: rec.RequestID, Action: rec.Action, RequestHash: rec.RequestHash,
		StatusCode: rec.StatusCode, Response: string(rec.Response), CreatedAt: ts,
	}
}

func writeSnapshotTemp(dir, prefix string, data []byte) (string, error) {
	tmp, err := tempPath(dir, prefix)
	if err != nil {
		return "", err
	}
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, taskFileMode)
	if err != nil {
		return "", err
	}
	if err := f.Chmod(taskFileMode); err != nil {
		f.Close()
		os.Remove(tmp)
		return "", err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		os.Remove(tmp)
		return "", err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		os.Remove(tmp)
		return "", err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return "", err
	}
	return tmp, nil
}

func (s *Store) createTaskFileLocked(st *taskState) error {
	tasksDir := filepath.Join(s.dataDir, tasksDirName)
	st.seq = 1
	st.batches = 0
	ts := nowUTC()
	line, err := marshalSnapshotLine(st, ts)
	if err != nil {
		return err
	}
	tmp, err := writeSnapshotTemp(tasksDir, st.rec.ID, line)
	if err != nil {
		return err
	}
	defer os.Remove(tmp)
	if err := s.hook("before_create_rename"); err != nil {
		return err
	}
	if _, err := os.Lstat(st.path); err == nil {
		return fmt.Errorf("task file %s already exists", filepath.Base(st.path))
	}
	if err := os.Rename(tmp, st.path); err != nil {
		return err
	}
	if err := syncDir(tasksDir); err != nil {
		return err
	}
	st.fileSize = int64(len(line))
	return nil
}

// compactTaskLocked rewrites one task file as a fresh leading snapshot at the
// latest sequence via temp + fsync + rename + directory fsync.
func (s *Store) compactTaskLocked(st *taskState) error {
	dir := filepath.Dir(st.path)
	ts := nowUTC()
	line, err := marshalSnapshotLine(st, ts)
	if err != nil {
		return err
	}
	tmp, err := writeSnapshotTemp(dir, st.rec.ID, line)
	if err != nil {
		return err
	}
	defer os.Remove(tmp)
	if err := s.hook("before_compact_rename"); err != nil {
		return err
	}
	if err := os.Rename(tmp, st.path); err != nil {
		return err
	}
	if err := syncDir(dir); err != nil {
		return err
	}
	st.batches = 0
	st.fileSize = int64(len(line))
	return nil
}

func cleanTaskTemps(dir string) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			_ = os.Remove(filepath.Join(dir, e.Name()))
		}
	}
	return nil
}

func taskFileNames(dir string) ([]string, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	names := make([]string, 0, len(entries))
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, ".tmp-") {
			continue
		}
		if e.IsDir() || !strings.HasSuffix(name, ".jsonl") {
			return nil, fmt.Errorf("unexpected entry %q in tasks directory", name)
		}
		id := strings.TrimSuffix(name, ".jsonl")
		if !safeIDPattern.MatchString(id) {
			return nil, fmt.Errorf("invalid task filename %q", name)
		}
		names = append(names, name)
	}
	return names, nil
}

func validateLoadedWorkerAgainstConfig(st *taskState, cfg *config.NodeConfig, dataDir string) error {
	if !isActiveStatus(st.rec.Status) {
		return nil
	}
	var project *config.ProjectConfig
	for i := range cfg.Projects {
		if cfg.Projects[i].ID == st.rec.ProjectID {
			project = &cfg.Projects[i]
			break
		}
	}
	if project == nil {
		return fmt.Errorf("active Worker %s references project %q that is missing from config.json", st.rec.ID, st.rec.ProjectID)
	}
	if st.rec.ProjectRoot == "" {
		return fmt.Errorf("active Worker %s has no frozen project root", st.rec.ID)
	}
	canonRoot, err := config.CanonicalPath(st.rec.ProjectRoot)
	if err != nil {
		return fmt.Errorf("active Worker %s frozen project root is invalid: %w", st.rec.ID, err)
	}
	if canonRoot != project.Root {
		return fmt.Errorf("active Worker %s frozen project root %q does not match configured project root %q", st.rec.ID, canonRoot, project.Root)
	}
	return nil
}
