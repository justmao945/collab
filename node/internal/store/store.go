package store

import (
	"fmt"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

// Open initializes the file-only store under dataDir. It acquires the
// persistent node.lock, rejects legacy artifacts, loads/bootstraps config.json,
// validates devices.json and all task journals, and cleans stale temp files.
func Open(dataDir string) (*Store, error) {
	dir, err := ensureDataDir(dataDir)
	if err != nil {
		return nil, err
	}
	if err := rejectLegacyArtifacts(dir); err != nil {
		return nil, err
	}
	lockFile, err := acquireNodeLock(dir)
	if err != nil {
		return nil, err
	}
	closeLock := true
	defer func() {
		if closeLock {
			_ = lockFile.Close()
		}
	}()
	cleanDataDirTemps(dir)
	cfg, _, err := config.LoadOrBootstrap(dir)
	if err != nil {
		return nil, err
	}
	if _, err := LoadOrCreateChannelKey(dir); err != nil {
		return nil, err
	}
	s := &Store{
		dataDir: dir, cfg: cfg, lockF: lockFile,
		tasks: map[string]*taskState{}, idem: map[string]idemEntry{}, pending: map[string]pendingRequest{},
		devices: map[string]*model.Device{}, deviceTokenHash: map[string]string{},
	}
	if err := s.loadDevices(cfg.NodeID); err != nil {
		return nil, err
	}
	tasksDir, err := ensureDataSubdir(dir, tasksDirName)
	if err != nil {
		return nil, err
	}
	if err := cleanTaskTemps(tasksDir); err != nil {
		return nil, fmt.Errorf("clean task temp files: %w", err)
	}
	names, err := taskFileNames(tasksDir)
	if err != nil {
		return nil, err
	}
	sort.Strings(names)
	truncated := make([]string, 0)
	for _, name := range names {
		id := strings.TrimSuffix(name, ".jsonl")
		st, wasTruncated, err := loadTaskFile(filepath.Join(tasksDir, name), id)
		if err != nil {
			return nil, err
		}
		if wasTruncated {
			truncated = append(truncated, id)
		}
		if _, dup := s.tasks[id]; dup {
			return nil, fmt.Errorf("duplicate task %s", id)
		}
		for _, it := range st.idempotency {
			if _, dup := s.idem[it.RequestID]; dup {
				return nil, fmt.Errorf("duplicate requestId %q across task files", it.RequestID)
			}
			s.idem[it.RequestID] = idemEntry{rec: taskIdemToModel(it), workerID: id}
		}
		if err := validateLoadedWorkerAgainstConfig(st, cfg, dir); err != nil {
			return nil, err
		}
		s.tasks[id] = st
	}
	if err := s.ensureLogsDir(); err != nil {
		return nil, err
	}
	s.cleanupLogs(time.Now().UTC())
	for _, id := range truncated {
		s.AddLog("warning", "store", "truncated final unterminated torn append in task "+id)
	}
	closeLock = false
	return s, nil
}

func (s *Store) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.lockF != nil {
		_ = s.lockF.Close()
		s.lockF = nil
	}
	return nil
}

func (s *Store) NodeID() string   { return s.cfg.NodeID }
func (s *Store) NodeName() string { return s.cfg.NodeName }
func (s *Store) Listen() string   { return s.cfg.Listen }

func (s *Store) Config() config.NodeConfig {
	out := *s.cfg
	out.Projects = append([]config.ProjectConfig{}, s.cfg.Projects...)
	out.ProviderKeys = make(map[string]string, len(s.cfg.ProviderKeys))
	for k, v := range s.cfg.ProviderKeys {
		out.ProviderKeys[k] = v
	}
	out.Agents = config.CopyAgentsConfig(s.cfg.Agents)
	if s.cfg.Omp != nil {
		omp := *s.cfg.Omp
		out.Omp = &omp
	}
	if s.cfg.Relay != nil {
		relay := *s.cfg.Relay
		out.Relay = &relay
	}
	out.MCP = config.CopyMCPConfig(s.cfg.MCP)
	return out
}

func (s *Store) Projects() []config.ProjectConfig {
	return append([]config.ProjectConfig{}, s.cfg.Projects...)
}

func (s *Store) GetProject(id string) (config.ProjectConfig, error) {
	for _, p := range s.cfg.Projects {
		if p.ID == id {
			return p, nil
		}
	}
	return config.ProjectConfig{}, ErrNotFound
}

func (s *Store) ProviderKey(providerID string) (string, bool) {
	key, ok := s.cfg.ProviderKeys[providerID]
	return key, ok && strings.TrimSpace(key) != ""
}

func (s *Store) ProviderConfigured() map[string]bool {
	out := map[string]bool{}
	for id, key := range s.cfg.ProviderKeys {
		if strings.TrimSpace(key) != "" {
			out[id] = true
		}
	}
	return out
}

// CanonicalDataDir returns the resolved dataDir used for read containment.
func (s *Store) CanonicalDataDir() string { return s.dataDir }

func (s *Store) sortedTaskIDsLocked() []string {
	ids := make([]string, 0, len(s.tasks))
	for id := range s.tasks {
		ids = append(ids, id)
	}
	sort.Slice(ids, func(i, j int) bool {
		a, b := s.tasks[ids[i]].rec, s.tasks[ids[j]].rec
		if a.CreatedAt != b.CreatedAt {
			return a.CreatedAt < b.CreatedAt
		}
		return a.ID < b.ID
	})
	return ids
}

// GetWorker returns a deep copy of the authoritative WorkerRecord.
func (s *Store) GetWorker(id string) (model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[id]
	if st == nil {
		return model.WorkerRecord{}, ErrNotFound
	}
	return copyWorkerRecord(st.rec), nil
}

// ListWorkers returns all WorkerRecords in creation order.
func (s *Store) ListWorkers() ([]model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	ids := s.sortedTaskIDsLocked()
	out := make([]model.WorkerRecord, 0, len(ids))
	for _, id := range ids {
		out = append(out, copyWorkerRecord(s.tasks[id].rec))
	}
	return out, nil
}

// ListWorkerSummaries returns WorkerSummary records in creation order, with
// optional active filter and after-id pagination.
func (s *Store) ListWorkerSummaries(activeOnly bool, afterID string, limit int) ([]model.WorkerSummary, string, error) {
	if limit <= 0 {
		limit = 100
	}
	if limit > 200 {
		limit = 200
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	ids := s.sortedTaskIDsLocked()
	start := 0
	if afterID != "" {
		found := false
		for i, id := range ids {
			if id == afterID {
				start = i + 1
				found = true
				break
			}
		}
		if !found {
			return nil, "", ErrNotFound
		}
	}
	now := time.Now().UTC()
	out := make([]model.WorkerSummary, 0, limit)
	next := ""
	for _, id := range ids[start:] {
		rec := s.tasks[id].rec
		if activeOnly && !isActiveStatus(rec.Status) {
			continue
		}
		if len(out) == limit {
			next = out[len(out)-1].ID
			break
		}
		out = append(out, rec.Summary(now))
	}
	return out, next, nil
}

// CountActiveWorkers counts queued/running Workers, optionally per project.
func (s *Store) CountActiveWorkers(projectID string) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, st := range s.tasks {
		if !isActiveStatus(st.rec.Status) {
			continue
		}
		if projectID == "" || st.rec.ProjectID == projectID {
			n++
		}
	}
	return n, nil
}

// CountActiveOmpWorkers counts queued/running Workers executed by omp.
func (s *Store) CountActiveOmpWorkers() (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	n := 0
	for _, st := range s.tasks {
		if isActiveStatus(st.rec.Status) && st.rec.Executor == "omp" {
			n++
		}
	}
	return n, nil
}
