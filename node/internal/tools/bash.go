package tools

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"
)

type limitedBuffer struct {
	mu        sync.Mutex
	buf       bytes.Buffer
	limit     int
	truncated bool
}

func (b *limitedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.buf.Len() < b.limit {
		remain := b.limit - b.buf.Len()
		if len(p) > remain {
			b.buf.Write(p[:remain])
			b.truncated = true
		} else {
			b.buf.Write(p)
		}
	} else if len(p) > 0 {
		b.truncated = true
	}
	// Report all bytes consumed so the child never blocks on a full pipe.
	return len(p), nil
}

func (b *limitedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func (b *limitedBuffer) WasTruncated() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.truncated
}

// bashChildEnvironment adds the Worker's deliverables directory, if prepared,
// to the allowlisted bash environment without exposing Node provider keys.
func bashChildEnvironment(artifactsDir string) []string {
	env := safeChildEnvironment()
	dir := strings.TrimSpace(artifactsDir)
	if dir == "" {
		return env
	}
	prefix := "COLLAB_ARTIFACTS_DIR="
	out := make([]string, 0, len(env)+1)
	for _, kv := range env {
		if strings.HasPrefix(kv, prefix) {
			continue
		}
		out = append(out, kv)
	}
	return append(out, prefix+dir)
}

func safeChildEnvironment() []string {
	allowExact := map[string]bool{
		"PATH": true, "HOME": true, "TMPDIR": true, "TMP": true, "TEMP": true,
		"LANG": true, "USER": true, "LOGNAME": true, "SHELL": true,
		"GOPATH": true, "GOMODCACHE": true, "GOCACHE": true,
		"NPM_CONFIG_CACHE": true,
		"XDG_CACHE_HOME":   true, "XDG_CONFIG_HOME": true, "XDG_DATA_HOME": true,
	}
	out := make([]string, 0, 16)
	hasPath := false
	for _, kv := range os.Environ() {
		name, _, ok := strings.Cut(kv, "=")
		if !ok {
			continue
		}
		if allowExact[name] || strings.HasPrefix(name, "LC_") {
			if name == "PATH" {
				hasPath = true
			}
			out = append(out, kv)
		}
	}
	if !hasPath {
		out = append(out, "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
	}
	out = append(out, "TERM=dumb", "GIT_TERMINAL_PROMPT=0")
	return out
}

func killProcessGroup(pid int, sig syscall.Signal) {
	if pid <= 0 {
		return
	}
	_ = syscall.Kill(-pid, sig)
}

var checkCommandPattern = regexp.MustCompile(`(^|[;&|()]\s*)((?:[A-Za-z0-9_./-]*/)?(?:go\s+(?:test|vet|build)|npm\s+(?:test|run\s+(?:test|build|lint|check))|pnpm\s+(?:test|build|lint)|yarn\s+(?:test|build|lint)|pytest|python3?\s+-m\s+pytest|cargo\s+(?:test|build|check)|make\s+(?:test|check)|gradle\s+test|\./gradlew\s+test|jest|vitest|ruff|golangci-lint)\b)`)

// bashPipeWaitDelay bounds how long exec.Cmd.Wait may wait for stdout/stderr
// pipes after the shell exits. A detached descendant (for example one that
// called setsid) can keep those pipes open without being in our killed process
// group; WaitDelay closes our read ends so the tool cannot hang indefinitely.
const bashPipeWaitDelay = 250 * time.Millisecond

func classifyCheckCommand(command string) bool {
	return checkCommandPattern.MatchString(strings.TrimSpace(command))
}

// CheckCommandEvidence applies the native bash test-evidence heuristic and
// returns the formatted evidence entry when the command looks like verification.
func CheckCommandEvidence(command, status string) (string, bool) {
	if !classifyCheckCommand(command) {
		return "", false
	}
	if len(command) > 200 {
		command = command[:200] + "…"
	}
	return fmt.Sprintf("%s (%s)", command, status), true
}

func (r *Registry) runBash(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Command   string `json:"command"`
		Cwd       string `json:"cwd"`
		TimeoutMS int    `json:"timeout_ms"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if strings.TrimSpace(args.Command) == "" {
		return failure(errors.New("command is required"))
	}
	if len(args.Command) > r.limits.MaxCommandBytes {
		return failure(fmt.Errorf("command exceeds the %d byte limit", r.limits.MaxCommandBytes))
	}
	cwdRel, err := cleanRelative(args.Cwd, true)
	if err != nil {
		return failure(err)
	}
	info, err := r.root.Stat(cwdRel)
	if err != nil {
		return failure(fmt.Errorf("cwd: %w", err))
	}
	if !info.IsDir() {
		return failure(errors.New("cwd is not a directory"))
	}
	cwd := r.rootPath
	if cwdRel != "." {
		cwd = filepath.Join(r.rootPath, filepath.FromSlash(cwdRel))
	}
	timeout := r.limits.CommandTimeout
	if timeout <= 0 {
		timeout = 120 * time.Second
	}
	if args.TimeoutMS > 0 {
		requested := time.Duration(args.TimeoutMS) * time.Millisecond
		if requested < timeout {
			timeout = requested
		}
	}
	if timeout < time.Millisecond {
		timeout = time.Millisecond
	}

	cmd := exec.Command("/bin/sh", "-c", args.Command)
	cmd.Dir = cwd
	cmd.Env = bashChildEnvironment(r.options.ArtifactsDir)
	cmd.Stdin = nil
	stdout := &limitedBuffer{limit: r.limits.MaxBashOutputBytes}
	stderr := &limitedBuffer{limit: r.limits.MaxBashOutputBytes}
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	cmd.WaitDelay = bashPipeWaitDelay
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	start := time.Now()
	if err := cmd.Start(); err != nil {
		return failure(fmt.Errorf("start command: %w", err))
	}
	pid := cmd.Process.Pid
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	timer := time.NewTimer(timeout)
	defer timer.Stop()

	var waitErr error
	timedOut := false
	aborted := false
	select {
	case waitErr = <-waitCh:
	case <-ctx.Done():
		aborted = true
		killProcessGroup(pid, syscall.SIGTERM)
		grace := r.limits.AbortGrace
		if grace <= 0 {
			grace = 2 * time.Second
		}
		select {
		case waitErr = <-waitCh:
		case <-time.After(grace):
			killProcessGroup(pid, syscall.SIGKILL)
			waitErr = <-waitCh
		}
	case <-timer.C:
		timedOut = true
		killProcessGroup(pid, syscall.SIGTERM)
		grace := r.limits.AbortGrace
		if grace <= 0 {
			grace = 2 * time.Second
		}
		select {
		case waitErr = <-waitCh:
		case <-time.After(grace):
			killProcessGroup(pid, syscall.SIGKILL)
			waitErr = <-waitCh
		}
	}
	duration := time.Since(start)
	exitCode := 0
	if waitErr != nil {
		var exitErr *exec.ExitError
		if errors.As(waitErr, &exitErr) {
			exitCode = exitErr.ExitCode()
		} else if errors.Is(waitErr, exec.ErrWaitDelay) {
			// The shell process itself exited successfully; only an orphaned
			// descendant kept our output pipes open until WaitDelay.
			if cmd.ProcessState != nil {
				exitCode = cmd.ProcessState.ExitCode()
			}
		} else {
			exitCode = -1
		}
	}
	baseResult := func() map[string]any {
		return map[string]any{
			"command":    args.Command,
			"exitCode":   exitCode,
			"stdout":     stdout.String(),
			"stderr":     stderr.String(),
			"truncated":  stdout.WasTruncated() || stderr.WasTruncated(),
			"timedOut":   timedOut,
			"aborted":    aborted,
			"durationMs": duration.Milliseconds(),
		}
	}
	if aborted {
		fields := baseResult()
		fields["ok"] = false
		fields["error"] = "command aborted"
		raw, _ := json.Marshal(fields)
		return Outcome{Content: string(raw)}
	}
	result := baseResult()
	effects := Outcome{}
	status := fmt.Sprintf("exit %d", exitCode)
	if timedOut {
		status = "timed out"
	}
	if evidence, ok := CheckCommandEvidence(args.Command, status); ok {
		effects.TestEvidence = []string{evidence}
	}
	return success(result, effects)
}
