package agent

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

const (
	maxOmpStderrBytes = 8 << 10
	maxOmpLogBytes    = 1000
)

const defaultChildPath = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

// ompChildEnvironment returns the allowlisted child environment. Provider keys
// and other Node internals never enter an omp subprocess.
func ompChildEnvironment() []string {
	allowed := map[string]bool{
		"HOME": true, "USER": true, "LOGNAME": true, "PATH": true, "SHELL": true,
		"LANG": true, "TMPDIR": true,
		"HTTP_PROXY": true, "HTTPS_PROXY": true, "NO_PROXY": true,
	}
	for name := range map[string]bool{
		"home": true, "user": true, "logname": true, "path": true, "shell": true,
		"lang": true, "tmpdir": true, "http_proxy": true, "https_proxy": true, "no_proxy": true,
	} {
		allowed[name] = true
	}
	out := make([]string, 0, 24)
	hasPath := false
	for _, kv := range os.Environ() {
		name, _, ok := strings.Cut(kv, "=")
		if !ok || name == "TERM" || name == "term" {
			continue
		}
		lower := strings.ToLower(name)
		ok = allowed[name] || allowed[lower] ||
			strings.HasPrefix(name, "LC_") || strings.HasPrefix(lower, "lc_") ||
			strings.HasPrefix(name, "XDG_") || strings.HasPrefix(lower, "xdg_")
		if !ok {
			continue
		}
		if name == "PATH" || name == "path" {
			hasPath = true
		}
		out = append(out, kv)
	}
	if !hasPath {
		out = append(out, "PATH="+defaultChildPath)
	}
	out = append(out, "TERM=dumb")
	return out
}

// tailBuffer keeps only the last limit bytes written to it.
type tailBuffer struct {
	mu    sync.Mutex
	limit int
	buf   []byte
}

func newTailBuffer(limit int) *tailBuffer { return &tailBuffer{limit: limit} }

func (t *tailBuffer) Write(p []byte) (int, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.limit <= 0 {
		return len(p), nil
	}
	if len(p) >= t.limit {
		t.buf = append(t.buf[:0], p[len(p)-t.limit:]...)
		return len(p), nil
	}
	t.buf = append(t.buf, p...)
	if len(t.buf) > t.limit {
		t.buf = append(t.buf[:0], t.buf[len(t.buf)-t.limit:]...)
	}
	return len(p), nil
}

func (t *tailBuffer) String() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return string(t.buf)
}

type ompExit struct {
	code    int
	waitErr error
}

type ompProcess struct {
	cmd        *exec.Cmd
	pid        int
	stdin      *os.File
	stdout     *os.File
	stderrR    *os.File
	stderr     *tailBuffer
	grace      time.Duration
	exitMu     sync.Mutex
	exit       *ompExit
	exited     chan struct{}
	stderrDone chan struct{}
	closeOnce  sync.Once
	stdinOnce  sync.Once
}

func ompSessionDir(dataDir string) (string, error) {
	if strings.TrimSpace(dataDir) == "" {
		return "", errors.New("dataDir is unavailable for omp sessions")
	}
	dir := filepath.Join(dataDir, "omp-sessions")
	if info, err := os.Lstat(dir); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return "", errors.New("omp-sessions must be a real directory")
		}
		if err := os.Chmod(dir, 0o700); err != nil {
			return "", fmt.Errorf("omp-sessions permissions: %w", err)
		}
		return dir, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", fmt.Errorf("omp-sessions: %w", err)
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", fmt.Errorf("create omp-sessions: %w", err)
	}
	if err := os.Chmod(dir, 0o700); err != nil {
		return "", fmt.Errorf("omp-sessions permissions: %w", err)
	}
	info, err := os.Lstat(dir)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return "", errors.New("omp-sessions is not a real directory")
	}
	return dir, nil
}

func buildOmpLaunchArgs(rec model.WorkerRecord, sessionDir, prompt string) ([]string, error) {
	root := strings.TrimSpace(rec.ProjectRoot)
	if root == "" {
		return nil, errors.New("omp worker has no frozen project root")
	}
	info, err := os.Stat(root)
	if err != nil || !info.IsDir() {
		if err == nil {
			err = errors.New("not a directory")
		}
		return nil, fmt.Errorf("project root: %w", err)
	}
	sessionID := strings.ToLower(strings.TrimSpace(rec.SessionID))
	if sessionID == "" {
		return nil, errors.New("omp worker has no session id")
	}
	if strings.TrimSpace(prompt) == "" {
		prompt = config.PromptForProfileID(rec.ProfileID)
	}
	args := []string{
		"--mode", "rpc", "--no-ui",
		"--cwd", root,
		"--session-id", sessionID,
		"--session-dir", sessionDir,
	}
	if modelID := strings.TrimSpace(rec.ModelID); modelID != "" && !rec.OmpResolvedModel {
		args = append(args, "--model", modelID)
	} else if role := config.OmpRoleForProfileID(rec.ProfileID); role != "" {
		args = append(args, "--model", "@"+role)
	}
	if thinking := strings.TrimSpace(rec.Effort); thinking != "" {
		args = append(args, "--thinking", thinking)
	}
	args = append(args, "--append-system-prompt", prompt)
	return args, nil
}

func startOmpProcess(binary string, args []string, grace time.Duration) (*ompProcess, error) {
	inR, inW, err := os.Pipe()
	if err != nil {
		return nil, fmt.Errorf("omp stdin pipe: %w", err)
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		inR.Close()
		inW.Close()
		return nil, fmt.Errorf("omp stdout pipe: %w", err)
	}
	errR, errW, err := os.Pipe()
	if err != nil {
		inR.Close()
		inW.Close()
		outR.Close()
		outW.Close()
		return nil, fmt.Errorf("omp stderr pipe: %w", err)
	}
	cmd := exec.Command(binary, args...)
	cmd.Stdin = inR
	cmd.Stdout = outW
	cmd.Stderr = errW
	cmd.Env = ompChildEnvironment()
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		inR.Close()
		inW.Close()
		outR.Close()
		outW.Close()
		errR.Close()
		errW.Close()
		return nil, fmt.Errorf("start omp: %w", err)
	}
	// Parent copies of child-side descriptors are closed after Start.
	inR.Close()
	outW.Close()
	errW.Close()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	p := &ompProcess{
		cmd: cmd, pid: cmd.Process.Pid,
		stdin: inW, stdout: outR, stderrR: errR,
		stderr: newTailBuffer(maxOmpStderrBytes), grace: grace,
		exited: make(chan struct{}), stderrDone: make(chan struct{}),
	}
	go func() {
		_, _ = io.Copy(p.stderr, errR)
		_ = errR.Close()
		close(p.stderrDone)
	}()
	go func() {
		waitErr := cmd.Wait()
		res := ompExit{code: 0, waitErr: waitErr}
		if waitErr != nil {
			var exitErr *exec.ExitError
			if errors.As(waitErr, &exitErr) {
				res.code = exitErr.ExitCode()
			} else {
				res.code = -1
			}
		}
		p.exitMu.Lock()
		p.exit = &res
		p.exitMu.Unlock()
		close(p.exited)
	}()
	return p, nil
}

func (p *ompProcess) closeStdin() {
	p.stdinOnce.Do(func() { _ = p.stdin.Close() })
}

func (p *ompProcess) signalGroup(sig syscall.Signal) {
	if p.pid <= 0 {
		return
	}
	_ = syscall.Kill(-p.pid, sig)
}

func (p *ompProcess) wait(ctx context.Context) (ompExit, error) {
	select {
	case <-p.exited:
		p.exitMu.Lock()
		res := *p.exit
		p.exitMu.Unlock()
		return res, nil
	case <-ctx.Done():
		return ompExit{}, ctx.Err()
	}
}

func (p *ompProcess) isExited() bool {
	select {
	case <-p.exited:
		return true
	default:
		return false
	}
}

// terminate asks the process group to stop with SIGTERM, waits grace, then
// force-kills with SIGKILL and reaps the child.
func (p *ompProcess) terminate() {
	p.closeStdin()
	if !p.isExited() {
		p.signalGroup(syscall.SIGTERM)
		waitCtx, cancel := context.WithTimeout(context.Background(), p.grace)
		_, _ = p.wait(waitCtx)
		cancel()
	}
	if !p.isExited() {
		p.signalGroup(syscall.SIGKILL)
		waitCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		_, _ = p.wait(waitCtx)
		cancel()
	}
}

func (p *ompProcess) close() {
	p.closeOnce.Do(func() {
		p.closeStdin()
		_ = p.stdout.Close()
		_ = p.stderrR.Close()
	})
}

func (p *ompProcess) stderrText() string {
	select {
	case <-p.stderrDone:
	default:
		select {
		case <-p.stderrDone:
		case <-time.After(200 * time.Millisecond):
		}
	}
	return p.stderr.String()
}
