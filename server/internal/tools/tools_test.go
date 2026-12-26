package tools

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/server/internal/provider"
)

func newRegistry(t *testing.T, limits Limits) (*Registry, string) {
	t.Helper()
	root := t.TempDir()
	if err := os.MkdirAll(filepath.Join(root, "sub"), 0o755); err != nil {
		t.Fatal(err)
	}
	reg, err := New(root, limits)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reg.Close() })
	return reg, root
}

func runTool(t *testing.T, reg *Registry, ctx context.Context, name string, args map[string]any) (map[string]any, Outcome) {
	t.Helper()
	raw, err := json.Marshal(args)
	if err != nil {
		t.Fatal(err)
	}
	out := reg.Run(ctx, name, raw)
	var body map[string]any
	if err := json.Unmarshal([]byte(out.Content), &body); err != nil {
		t.Fatalf("%s output is not JSON: %q err=%v", name, out.Content, err)
	}
	return body, out
}

func TestFileToolsEditWriteReadAndEffects(t *testing.T) {
	reg, root := newRegistry(t, DefaultLimits())
	ctx := context.Background()

	body, out := runTool(t, reg, ctx, "write", map[string]any{"path": "sub/a.txt", "content": "one\ntwo\ntwo\n"})
	if body["ok"] != true || body["created"] != true || len(out.ChangedPaths) != 1 || out.ChangedPaths[0] != "sub/a.txt" {
		t.Fatalf("write body=%v effects=%+v", body, out)
	}
	body, _ = runTool(t, reg, ctx, "read", map[string]any{"path": "sub/a.txt", "offset": 2, "limit": 1})
	if body["content"] != "two\n" || body["truncated"] != true || body["totalLines"] != float64(3) {
		t.Fatalf("read = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "edit", map[string]any{"path": "sub/a.txt", "old_string": "two", "new_string": "three", "replace_all": true})
	if body["ok"] != true || body["replacements"] != float64(2) || body["changed"] != true {
		t.Fatalf("edit = %v", body)
	}
	body, out = runTool(t, reg, ctx, "edit", map[string]any{"path": "sub/a.txt", "old_string": "two", "new_string": "x"})
	if body["ok"] != false || len(out.ChangedPaths) != 0 {
		t.Fatalf("missing edit = %v effects=%+v", body, out)
	}
	if got, _ := os.ReadFile(filepath.Join(root, "sub", "a.txt")); string(got) != "one\nthree\nthree\n" {
		t.Fatalf("file content = %q", got)
	}
	// Editing to an identical value is successful but does not report a change.
	body, out = runTool(t, reg, ctx, "edit", map[string]any{"path": "sub/a.txt", "old_string": "one", "new_string": "one"})
	if body["ok"] != true || len(out.ChangedPaths) != 0 {
		t.Fatalf("no-op edit = %v effects=%+v", body, out)
	}
}

func TestFileToolsBoundsAndConfinement(t *testing.T) {
	limits := DefaultLimits()
	limits.MaxWriteBytes = 64
	limits.MaxReadBytes = 32
	limits.MaxReadFileBytes = 128
	reg, root := newRegistry(t, limits)
	ctx := context.Background()
	outside := filepath.Join(t.TempDir(), "outside.txt")
	if err := os.WriteFile(outside, []byte("outside-secret\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(root, "escape")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "big.txt"), []byte(strings.Repeat("x", 200)), 0o600); err != nil {
		t.Fatal(err)
	}

	for _, args := range []map[string]any{
		{"path": "../outside"},
		{"path": outside},
		{"path": "escape"},
		{"path": "big.txt"},
	} {
		body, _ := runTool(t, reg, ctx, "read", args)
		if body["ok"] != false {
			t.Fatalf("read %v should fail: %v", args, body)
		}
	}
	body, out := runTool(t, reg, ctx, "write", map[string]any{"path": "escape", "content": "overwrite"})
	if body["ok"] != false || len(out.ChangedPaths) != 0 {
		t.Fatalf("symlink write = %v effects=%+v", body, out)
	}
	if got, _ := os.ReadFile(outside); string(got) != "outside-secret\n" {
		t.Fatalf("outside file changed: %q", got)
	}
	body, _ = runTool(t, reg, ctx, "write", map[string]any{"path": "too-big.txt", "content": strings.Repeat("y", 65)})
	if body["ok"] != false {
		t.Fatalf("oversize write = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "write", map[string]any{"path": "valid.txt", "content": strings.Repeat("z", 30)})
	if body["ok"] != true {
		t.Fatalf("valid write = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "read", map[string]any{"path": "valid.txt", "limit": 10})
	if body["ok"] != true || body["content"] != strings.Repeat("z", 30) {
		t.Fatalf("bounded read = %v", body)
	}
	// Make a multi-line bounded output trigger byte truncation.
	body, _ = runTool(t, reg, ctx, "write", map[string]any{"path": "lines.txt", "content": "1234567890\n1234567890\n1234567890\n1\n"})
	if body["ok"] != true {
		t.Fatalf("write lines = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "read", map[string]any{"path": "lines.txt"})
	if body["ok"] != true || body["truncated"] != true {
		t.Fatalf("byte-truncated read = %v", body)
	}
}

func TestListGlobAndGrepAreBounded(t *testing.T) {
	limits := DefaultLimits()
	limits.MaxGrepMatches = 2
	limits.MaxGlobResults = 2
	limits.MaxReadFileBytes = 1024
	reg, root := newRegistry(t, limits)
	ctx := context.Background()
	for path, content := range map[string]string{
		"a.txt":       "needle one\n",
		"sub/b.go":    "package b\nneedle two\nneedle three\n",
		"sub/c.txt":   "needle four\n",
		"sub/d.md":    "nothing\n",
		"sub/deep.go": "package deep\n",
	} {
		if err := os.WriteFile(filepath.Join(root, filepath.FromSlash(path)), []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink("/etc/hosts", filepath.Join(root, "sub", "escape")); err != nil {
		t.Fatal(err)
	}
	body, _ := runTool(t, reg, ctx, "list", map[string]any{"path": "sub"})
	if body["ok"] != true || body["truncated"] != false {
		t.Fatalf("list = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "glob", map[string]any{"pattern": "**/*.go", "limit": 1})
	if body["ok"] != true || body["truncated"] != true {
		t.Fatalf("bounded glob = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "glob", map[string]any{"pattern": "**/*.go"})
	matches, _ := body["matches"].([]any)
	if body["ok"] != true || len(matches) != 2 {
		t.Fatalf("glob = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "glob", map[string]any{"pattern": "../*.go"})
	if body["ok"] != false {
		t.Fatalf("escaping glob = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "needle", "path": "."})
	if body["ok"] != true || body["truncated"] != true {
		t.Fatalf("bounded grep = %v", body)
	}
	gmatches, _ := body["matches"].([]any)
	if len(gmatches) != 2 {
		t.Fatalf("grep matches = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "needle", "path": "sub", "glob": "*.txt"})
	if body["ok"] != true {
		t.Fatalf("filtered grep = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "[", "path": "."})
	if body["ok"] != false {
		t.Fatalf("invalid grep regex = %v", body)
	}
}

func TestBashStructuredOutputEnvironmentAndTimeout(t *testing.T) {
	limits := DefaultLimits()
	limits.CommandTimeout = 2 * time.Second
	limits.AbortGrace = 100 * time.Millisecond
	limits.MaxBashOutputBytes = 16
	reg, _ := newRegistry(t, limits)
	ctx := context.Background()
	t.Setenv(provider.EnvOpenCodeGoKey, "server-secret-key")
	body, out := runTool(t, reg, ctx, "bash", map[string]any{
		"command": "pwd | sed 's#.*/##'; printf 'abcdefghijklmnopqrstuvwxyz'; printf 'err' >&2; exit 7", "cwd": "sub",
	})
	if body["ok"] != true || body["exitCode"] != float64(7) || body["truncated"] != true {
		t.Fatalf("bash result = %v", body)
	}
	if !strings.HasPrefix(body["stdout"].(string), "sub\n") {
		t.Fatalf("cwd was not project/sub: %v", body)
	}
	// Ensure the child cannot see the server credential or its env name.
	body, _ = runTool(t, reg, ctx, "bash", map[string]any{"command": "env | grep -E 'server-secret-key|COLLAB_OPENCODE' || printf clean"})
	if strings.TrimSpace(body["stdout"].(string)) != "clean" {
		t.Fatalf("environment leaked credential: %v", body)
	}
	if len(out.TestEvidence) != 0 {
		t.Fatalf("non-check command produced evidence: %+v", out)
	}
	// Check classification records a truthful command/exit result, even when
	// the command is absent (exit 127).
	body, out = runTool(t, reg, ctx, "bash", map[string]any{"command": "go test ./definitely-not-a-package"})
	if !strings.Contains(body["stderr"].(string), "") || len(out.TestEvidence) != 1 || !strings.Contains(out.TestEvidence[0], "exit ") {
		t.Fatalf("failed check evidence = %v %+v", body, out)
	}

	start := time.Now()
	body, _ = runTool(t, reg, ctx, "bash", map[string]any{"command": "sleep 5", "timeout_ms": 80})
	if body["ok"] != true || body["timedOut"] != true || time.Since(start) > 2*time.Second {
		t.Fatalf("timeout result=%v elapsed=%v", body, time.Since(start))
	}
}

func TestBashAbortKillsProcessGroup(t *testing.T) {
	limits := DefaultLimits()
	limits.CommandTimeout = 10 * time.Second
	limits.AbortGrace = 200 * time.Millisecond
	reg, root := newRegistry(t, limits)
	ctx, cancel := context.WithCancel(context.Background())
	pidFile := filepath.Join(root, "pid")
	done := make(chan Outcome, 1)
	go func() {
		raw, _ := json.Marshal(map[string]any{"command": "echo $$ > pid; sleep 30"})
		done <- reg.Run(ctx, "bash", raw)
	}()
	deadline := time.Now().Add(3 * time.Second)
	var pid int
	for time.Now().Before(deadline) {
		raw, err := os.ReadFile(pidFile)
		if err == nil {
			pid, _ = strconv.Atoi(strings.TrimSpace(string(raw)))
			if pid > 0 {
				break
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	if pid <= 0 {
		t.Fatal("bash child did not start")
	}
	start := time.Now()
	cancel()
	select {
	case out := <-done:
		if !strings.Contains(out.Content, "command aborted") {
			t.Fatalf("abort result = %s", out.Content)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("bash tool did not return after abort")
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("abort took %v", elapsed)
	}
	deadline = time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		err := syscall.Kill(pid, 0)
		if errors.Is(err, syscall.ESRCH) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("process group child pid %d is still alive after abort", pid)
}

func killDetachedProcess(t *testing.T, pidFile string) func() {
	t.Helper()
	return func() {
		raw, err := os.ReadFile(pidFile)
		if err != nil {
			return
		}
		pid, err := strconv.Atoi(strings.TrimSpace(string(raw)))
		if err != nil || pid <= 0 {
			return
		}
		_ = syscall.Kill(-pid, syscall.SIGKILL)
		_ = syscall.Kill(pid, syscall.SIGKILL)
	}
}

func waitForFile(t *testing.T, path string, timeout time.Duration) bool {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if info, err := os.Stat(path); err == nil && info.Size() > 0 {
			return true
		}
		time.Sleep(10 * time.Millisecond)
	}
	return false
}

func TestBashEscapedDescendantHoldingPipeDoesNotHang(t *testing.T) {
	if runtime.GOOS != "linux" {
		t.Skip("setsid escaped-descendant test is Linux-specific")
	}
	setsidPath, err := exec.LookPath("setsid")
	if err != nil {
		t.Skipf("setsid not available: %v", err)
	}
	cases := []struct {
		name    string
		abort   bool
		timeout time.Duration
	}{
		{name: "timeout", timeout: 120 * time.Millisecond},
		{name: "abort", abort: true, timeout: 10 * time.Second},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			limits := DefaultLimits()
			limits.CommandTimeout = tc.timeout
			limits.AbortGrace = 150 * time.Millisecond
			reg, root := newRegistry(t, limits)
			pidPath := filepath.Join(root, "escaped.pid")
			readyPath := filepath.Join(root, "escaped.ready")
			t.Cleanup(killDetachedProcess(t, pidPath))
			command := fmt.Sprintf("%s sh -c 'echo $$ > escaped.pid; echo ready > escaped.ready; exec sleep 30' & sleep 30", setsidPath)
			raw, err := json.Marshal(map[string]any{"command": command})
			if err != nil {
				t.Fatal(err)
			}

			var out Outcome
			var start time.Time
			if tc.abort {
				ctx, cancel := context.WithCancel(context.Background())
				done := make(chan Outcome, 1)
				go func() { done <- reg.Run(ctx, "bash", raw) }()
				if !waitForFile(t, readyPath, 3*time.Second) {
					cancel()
					t.Fatal("detached descendant did not start")
				}
				start = time.Now()
				cancel()
				select {
				case out = <-done:
				case <-time.After(2 * time.Second):
					t.Fatal("bash tool hung on abort after escaped descendant held stdout open")
				}
			} else {
				start = time.Now()
				out = reg.Run(context.Background(), "bash", raw)
			}
			elapsed := time.Since(start)
			if elapsed > 2*time.Second {
				t.Fatalf("bash returned after %v with escaped descendant holding pipes", elapsed)
			}
			var body map[string]any
			if err := json.Unmarshal([]byte(out.Content), &body); err != nil {
				t.Fatalf("bash result is not JSON: %v content=%s", err, out.Content)
			}
			if tc.abort {
				if body["ok"] != false || body["aborted"] != true || body["timedOut"] != false || body["error"] != "command aborted" {
					t.Fatalf("aborted escaped-descendant result = %#v", body)
				}
			} else {
				if body["ok"] != true || body["timedOut"] != true || body["aborted"] != false {
					t.Fatalf("timed-out escaped-descendant result = %#v", body)
				}
			}
		})
	}
}
