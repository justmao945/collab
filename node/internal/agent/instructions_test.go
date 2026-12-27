package agent

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

type instructionCapture struct {
	mu   sync.Mutex
	reqs []provider.Request
}

func (c *instructionCapture) Stream(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
	c.mu.Lock()
	c.reqs = append(c.reqs, req)
	c.mu.Unlock()
	return finalResult("done", "stop"), nil
}

func (c *instructionCapture) requests() []provider.Request {
	c.mu.Lock()
	defer c.mu.Unlock()
	return append([]provider.Request(nil), c.reqs...)
}

func writeProjectFile(t *testing.T, root, rel string, data []byte) {
	t.Helper()
	p := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, data, 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestProjectInstructionsInitialContextAndOrder(t *testing.T) {
	const rootRule = "ROOT-PROJECT-RULE"
	const agentsRule = "AGENTS-PROJECT-RULE"
	rootLabel := "### Source: AGENTS.md\n"
	agentsLabel := "### Source: .agents/AGENTS.md\n"
	tests := []struct {
		name    string
		files   map[string]string
		want    []string
		absent  []string
		ordered bool
	}{
		{
			name:   "root only",
			files:  map[string]string{"AGENTS.md": rootRule + "\n"},
			want:   []string{rootLabel, rootRule},
			absent: []string{agentsLabel, agentsRule},
		},
		{
			name:   ".agents only",
			files:  map[string]string{".agents/AGENTS.md": agentsRule},
			want:   []string{agentsLabel, agentsRule},
			absent: []string{rootLabel, rootRule},
		},
		{
			name:    "both deterministic order",
			files:   map[string]string{"AGENTS.md": rootRule + "\n", ".agents/AGENTS.md": agentsRule + "\n"},
			want:    []string{rootLabel, rootRule, agentsLabel, agentsRule},
			ordered: true,
		},
		{
			name:   "missing files",
			absent: []string{"## Project instructions", rootRule, agentsRule},
		},
		{
			name:   "empty and whitespace files omitted",
			files:  map[string]string{"AGENTS.md": "", ".agents/AGENTS.md": " \n\t\n"},
			absent: []string{"## Project instructions", rootRule, agentsRule},
		},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			capture := &instructionCapture{}
			env := newAgentEnv(t, capture, "exact brief", config.DefaultLimits())
			for rel, content := range tc.files {
				writeProjectFile(t, env.root, rel, []byte(content))
			}
			env.start()
			done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
			if done.Result != "done" || done.Error != "" {
				t.Fatalf("worker = %+v", done)
			}
			reqs := capture.requests()
			if len(reqs) != 1 || len(reqs[0].Messages) != 2 {
				t.Fatalf("requests = %+v", reqs)
			}
			system := reqs[0].Messages[0]
			brief := reqs[0].Messages[1]
			if system.Role != "system" || brief.Role != "user" || brief.Content != "exact brief" {
				t.Fatalf("initial messages = %+v", reqs[0].Messages)
			}
			if !strings.Contains(system.Content, baseSystemPrompt) || !strings.Contains(system.Content, "Be exact.") {
				t.Fatalf("fixed Agent prompt was not preserved")
			}
			for _, want := range tc.want {
				if strings.Count(system.Content, want) != 1 {
					t.Fatalf("system missing/duplicated %q: %s", want, system.Content)
				}
			}
			for _, absent := range tc.absent {
				if strings.Contains(system.Content, absent) {
					t.Fatalf("system unexpectedly contains %q: %s", absent, system.Content)
				}
			}
			if tc.ordered {
				if strings.Index(system.Content, rootLabel) >= strings.Index(system.Content, agentsLabel) ||
					strings.Index(system.Content, rootRule) >= strings.Index(system.Content, agentsRule) {
					t.Fatalf("project instruction order is wrong: %s", system.Content)
				}
			}
		})
	}
}

func TestProjectInstructionFailuresFailWorker(t *testing.T) {
	tests := []struct {
		name     string
		setup    func(t *testing.T, root, outside string)
		want     []string
		secret   string
		needsUID bool
	}{
		{
			name: "invalid UTF-8",
			setup: func(t *testing.T, root, _ string) {
				data := append([]byte{0xff, 0xfe}, []byte("INVALID-SECRET")...)
				writeProjectFile(t, root, "AGENTS.md", data)
			},
			want:   []string{"AGENTS.md", "not valid UTF-8 text"},
			secret: "INVALID-SECRET",
		},
		{
			name: "oversize file",
			setup: func(t *testing.T, root, _ string) {
				writeProjectFile(t, root, "AGENTS.md", bytes.Repeat([]byte("Z"), maxProjectInstructionFileBytes+1))
			},
			want: []string{"AGENTS.md", "exceeds", "limit"},
		},
		{
			name: "combined oversize",
			setup: func(t *testing.T, root, _ string) {
				writeProjectFile(t, root, "AGENTS.md", bytes.Repeat([]byte("a"), maxProjectInstructionFileBytes))
				writeProjectFile(t, root, ".agents/AGENTS.md", bytes.Repeat([]byte("b"), maxProjectInstructionFileBytes))
			},
			want: []string{"combined size exceeds", "limit"},
		},
		{
			name: "non-regular file",
			setup: func(t *testing.T, root, _ string) {
				if err := os.Mkdir(filepath.Join(root, "AGENTS.md"), 0o700); err != nil {
					t.Fatal(err)
				}
			},
			want: []string{"AGENTS.md", "not a regular file"},
		},
		{
			name: "root symlink outside root",
			setup: func(t *testing.T, root, outside string) {
				target := filepath.Join(outside, "outside.md")
				if err := os.WriteFile(target, []byte("OUTSIDE-INSTRUCTION-SECRET"), 0o600); err != nil {
					t.Fatal(err)
				}
				if err := os.Symlink(target, filepath.Join(root, "AGENTS.md")); err != nil {
					t.Fatal(err)
				}
			},
			want:   []string{"AGENTS.md", "escapes project root"},
			secret: "OUTSIDE-INSTRUCTION-SECRET",
		},
		{
			name: "agents directory symlink outside root",
			setup: func(t *testing.T, root, outside string) {
				targetDir := filepath.Join(outside, "outside-agents")
				if err := os.Mkdir(targetDir, 0o700); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(filepath.Join(targetDir, "AGENTS.md"), []byte("OUTSIDE-AGENTS-SECRET"), 0o600); err != nil {
					t.Fatal(err)
				}
				if err := os.Symlink(targetDir, filepath.Join(root, ".agents")); err != nil {
					t.Fatal(err)
				}
			},
			want:   []string{".agents/AGENTS.md", "escapes project root"},
			secret: "OUTSIDE-AGENTS-SECRET",
		},
		{
			name: "directory component error",
			setup: func(t *testing.T, root, _ string) {
				if err := os.WriteFile(filepath.Join(root, ".agents"), []byte("not a directory"), 0o600); err != nil {
					t.Fatal(err)
				}
			},
			want: []string{".agents/AGENTS.md", "not a directory"},
		},
		{
			name: "unreadable file",
			setup: func(t *testing.T, root, _ string) {
				p := filepath.Join(root, "AGENTS.md")
				if err := os.WriteFile(p, []byte("PERMISSION-SECRET"), 0o600); err != nil {
					t.Fatal(err)
				}
				if err := os.Chmod(p, 0); err != nil {
					t.Fatal(err)
				}
			},
			want:     []string{"AGENTS.md", "permission denied"},
			secret:   "PERMISSION-SECRET",
			needsUID: true,
		},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			if tc.needsUID && os.Geteuid() == 0 {
				t.Skip("permission checks are bypassed by root")
			}
			var calls int32
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				atomic.AddInt32(&calls, 1)
				return finalResult("unexpected", "stop"), nil
			})
			env := newAgentEnv(t, streamer, "failure brief", config.DefaultLimits())
			var logMu sync.Mutex
			var logs []string
			env.sup.logf = func(level, source, message string) {
				logMu.Lock()
				logs = append(logs, message)
				logMu.Unlock()
			}
			tc.setup(t, env.root, t.TempDir())
			env.start()
			done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed")
			waitRuntimeGone(t, env.sup)
			if done.Error == "" || len(done.Error) > 1024 {
				t.Fatalf("failure error is not bounded: %q", done.Error)
			}
			for _, want := range tc.want {
				if !strings.Contains(done.Error, want) {
					t.Fatalf("failure error %q does not contain %q", done.Error, want)
				}
			}
			if strings.Contains(done.Error, env.root) ||
				(tc.secret != "" && strings.Contains(done.Error, tc.secret)) {
				t.Fatalf("failure error leaked path/content: %q", done.Error)
			}
			if atomic.LoadInt32(&calls) != 0 {
				t.Fatalf("provider called after instruction failure: %d", calls)
			}
			if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
				t.Fatalf("failed worker retained context: %v", err)
			}
			logMu.Lock()
			logText := strings.Join(logs, "\n")
			logMu.Unlock()
			if tc.secret != "" && strings.Contains(logText, tc.secret) {
				t.Fatalf("logs leaked instruction content: %q", logText)
			}
		})
	}
}

func TestRecoveryReusesPersistedProjectInstructions(t *testing.T) {
	capture := &instructionCapture{}
	env := newAgentEnv(t, capture, "snapshot brief", config.DefaultLimits())
	writeProjectFile(t, env.root, "AGENTS.md", []byte("ORIGINAL-ROOT-INSTRUCTION\n"))
	rootLabel := "### Source: AGENTS.md\n"
	env.sup.testCrash = func(stage string) bool { return stage == "start_committed" }
	env.start()
	waitRuntimeGone(t, env.sup)
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil {
		t.Fatalf("persisted context: %v", err)
	}
	if len(wc.Messages) != 2 || wc.Messages[1].Content != "snapshot brief" ||
		strings.Count(wc.Messages[0].Content, rootLabel) != 1 ||
		strings.Count(wc.Messages[0].Content, "ORIGINAL-ROOT-INSTRUCTION") != 1 {
		t.Fatalf("persisted initial messages = %+v", wc.Messages)
	}
	// Change both possible instruction sources after the StartWorker commit.
	writeProjectFile(t, env.root, "AGENTS.md", []byte("CHANGED-ROOT-INSTRUCTION\n"))
	writeProjectFile(t, env.root, ".agents/AGENTS.md", []byte("NEW-AGENTS-INSTRUCTION\n"))
	recoverEnv(t, env, capture)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after recovery")
	if done.Result != "done" || done.Error != "" {
		t.Fatalf("recovered worker = %+v", done)
	}
	reqs := capture.requests()
	if len(reqs) != 1 || len(reqs[0].Messages) != 2 {
		t.Fatalf("recovery requests = %+v", reqs)
	}
	system := reqs[0].Messages[0].Content
	if strings.Count(system, rootLabel) != 1 ||
		strings.Count(system, "ORIGINAL-ROOT-INSTRUCTION") != 1 ||
		strings.Contains(system, "CHANGED-ROOT-INSTRUCTION") ||
		strings.Contains(system, "NEW-AGENTS-INSTRUCTION") ||
		strings.Contains(system, ".agents/AGENTS.md") {
		t.Fatalf("recovery reloaded or duplicated instructions: %s", system)
	}
	if reqs[0].Messages[1].Content != "snapshot brief" {
		t.Fatalf("recovery brief = %+v", reqs[0].Messages[1])
	}
}

func TestProjectInstructionsReadBeforeStartCommit(t *testing.T) {
	capture := &instructionCapture{}
	env := newAgentEnv(t, capture, "timing brief", config.DefaultLimits())
	writeProjectFile(t, env.root, "AGENTS.md", []byte("OLD-INSTRUCTION\n"))
	entered := make(chan struct{})
	release := make(chan struct{})
	env.sup.beforeStartHook = func() {
		close(entered)
		<-release
	}
	env.start()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("worker did not reach start hook")
	}
	writeProjectFile(t, env.root, "AGENTS.md", []byte("NEW-INSTRUCTION\n"))
	close(release)
	if done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after start"); done.Error != "" {
		t.Fatalf("worker failed: %+v", done)
	}
	reqs := capture.requests()
	if len(reqs) != 1 || len(reqs[0].Messages) != 2 {
		t.Fatalf("requests = %+v", reqs)
	}
	system := reqs[0].Messages[0].Content
	if !strings.Contains(system, "NEW-INSTRUCTION") || strings.Contains(system, "OLD-INSTRUCTION") {
		t.Fatalf("instructions were not read after start commit boundary: %s", system)
	}
}
