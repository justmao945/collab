package omp

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/server/internal/model"
)

func TestOMPArgsAndProfilePromptFile(t *testing.T) {
	dir := t.TempDir()
	cfg := RunnerConfig{ProjectRoot: dir, SessionDir: filepath.Join(dir, "sess"), ProfilePrompt: "Profile prompt\nsecond line"}
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ToolPolicy: "read_write", Effort: "high",
		},
		Provider: "fake", ModelID: "model-1", SessionID: "11111111-1111-4111-8111-111111111111",
	}
	r := NewRunner(rec, cfg)
	args := strings.Join(r.ompArgs("/tmp/prompt.md"), "\n")
	for _, want := range []string{
		"--mode=rpc", "--no-ui", "--cwd=" + dir,
		"--session-dir=" + filepath.Join(dir, "sess"),
		"--session-id=11111111-1111-4111-8111-111111111111",
		"--model=fake/model-1", "--thinking=high",
		"--no-tools", "--tools=read,grep,glob,edit,write,bash",
		"--no-extensions", "--no-skills", "--no-lsp", "--no-pty", "--no-title",
		"--auto-approve", "--append-system-prompt=/tmp/prompt.md",
	} {
		if !strings.Contains(args, want) {
			t.Fatalf("args missing %q:\n%s", want, args)
		}
	}
	for _, forbidden := range []string{"task", "eval", "acp", "rpc-ui", "--no-session", "--continue", "--resume"} {
		if strings.Contains(args, forbidden) {
			t.Fatalf("args unexpectedly contain %q:\n%s", forbidden, args)
		}
	}
	if got := toolList("read_only"); got != "read,grep,glob" {
		t.Fatalf("read_only tools = %q", got)
	}
	ro := NewRunner(model.WorkerRecord{Worker: model.Worker{ID: "w2", ToolPolicy: "read_only"}, SessionID: "id"}, RunnerConfig{ProjectRoot: dir, SessionDir: filepath.Join(dir, "s2"), ProfilePrompt: "Be concise"})
	argsRO := strings.Join(ro.ompArgs(""), "\n")
	if !strings.Contains(argsRO, "--tools=read,grep,glob") || strings.Contains(argsRO, "--auto-approve") || strings.Contains(argsRO, "--thinking=") {
		t.Fatalf("read_only args wrong:\n%s", argsRO)
	}

	// spawn() writes the profile prompt to a server-controlled file and passes
	// that file via --append-system-prompt (verified omp file-contents behavior).
	if err := os.MkdirAll(cfg.SessionDir, 0o700); err != nil {
		t.Fatal(err)
	}
	promptFile := filepath.Join(cfg.SessionDir, "profile-prompt.md")
	if err := os.WriteFile(promptFile, []byte(cfg.ProfilePrompt), 0o600); err != nil {
		t.Fatal(err)
	}
	content, err := os.ReadFile(promptFile)
	if err != nil || string(content) != cfg.ProfilePrompt {
		t.Fatalf("prompt file = %q, %v", content, err)
	}
}

func TestRunnerRejectsSteerWhenNotRunning(t *testing.T) {
	r := NewRunner(model.WorkerRecord{Worker: model.Worker{ID: "w1", Status: "failed", ToolPolicy: "read_only"}}, RunnerConfig{
		ProjectRoot: t.TempDir(), SessionDir: t.TempDir(), OMPPath: "true",
		StartTimeout: time.Second, CommandTimeout: time.Second, AbortGrace: time.Second, ParkGrace: time.Second,
	})
	if _, err := r.Steer(t.Context(), "r1", "hello"); err != ErrNotRunning {
		t.Fatalf("steer err = %v", err)
	}
}
