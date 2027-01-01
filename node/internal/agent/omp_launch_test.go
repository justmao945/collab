package agent

import (
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/model"
)

func launchRec(t *testing.T, profileID, modelID, effort, prompt string) model.WorkerRecord {
	t.Helper()
	dir := t.TempDir()
	root := filepath.Join(dir, "project")
	if err := os.MkdirAll(root, 0o700); err != nil {
		t.Fatal(err)
	}
	return model.WorkerRecord{
		Worker: model.Worker{
			ID: "w-launch", ProjectID: "proj", ProfileID: profileID, ProfileRevision: config.AgentRevision,
			Title: "OMP launch task", ModelAlias: "omp", ModelName: "omp default", Effort: effort,
			Brief: "brief", Status: "queued", ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: root, ProfileName: "omp",
		ProfilePrompt: prompt, SessionID: "11111111-1111-4111-8111-111111111111",
		Executor: "omp", Provider: "omp", ModelID: modelID,
	}
}

func TestOmpLaunchArgsRoleMapping(t *testing.T) {
	sessionDir := t.TempDir()
	for _, tc := range []struct {
		profileID string
		role      string
		prompt    string
	}{
		{"omp-small", "@smol", config.PromptForProfileID("small")},
		{"omp-good", "@task", config.PromptForProfileID("good")},
		{"omp-slow", "@slow", config.PromptForProfileID("slow")},
		{"small", "@smol", config.PromptForProfileID("small")},
		{"good", "@task", config.PromptForProfileID("good")},
		{"slow", "@slow", config.PromptForProfileID("slow")},
	} {
		t.Run(tc.profileID, func(t *testing.T) {
			rec := launchRec(t, tc.profileID, "", "", "")
			args, err := buildOmpLaunchArgs(rec, sessionDir, rec.ProfilePrompt)
			if err != nil {
				t.Fatal(err)
			}
			want := []string{
				"--mode", "rpc", "--no-ui", "--cwd", rec.ProjectRoot,
				"--session-id", rec.SessionID, "--session-dir", sessionDir,
				"--model", tc.role, "--append-system-prompt", tc.prompt,
			}
			if !slices.Equal(args, want) {
				t.Fatalf("args = %v\nwant %v", args, want)
			}
			for _, arg := range args {
				if arg == "--thinking" || arg == "--tools" || arg == "--no-tools" {
					t.Fatalf("unexpected flag %q in %v", arg, args)
				}
			}
		})
	}
}

func TestOmpLaunchArgsExplicitModelThinkingAndPrompt(t *testing.T) {
	sessionDir := t.TempDir()
	rec := launchRec(t, "omp-good", "explicit-model", "max", "custom frozen prompt")
	args, err := buildOmpLaunchArgs(rec, sessionDir, rec.ProfilePrompt)
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		"--mode", "rpc", "--no-ui", "--cwd", rec.ProjectRoot,
		"--session-id", rec.SessionID, "--session-dir", sessionDir,
		"--model", "explicit-model", "--thinking", "max",
		"--append-system-prompt", "custom frozen prompt",
	}
	if !slices.Equal(args, want) {
		t.Fatalf("args = %v\nwant %v", args, want)
	}
}

func TestLegacyQueuedOmpRecordStartsFreshWithoutRole(t *testing.T) {
	env := newOmpAgentEnv(t)
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "omp-legacy-queued", ProjectID: "proj", ProfileID: "omp", ProfileRevision: 1,
			Name: "legacy omp", Title: "Legacy omp task", ModelAlias: "omp", ModelName: "omp default", Effort: "",
			Brief: "normal brief", Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: env.root, ProfileName: "omp Worker",
		ProfilePrompt: "", SessionID: idgen.UUID(),
		Executor: "omp", Provider: "omp", ModelID: "",
	}
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	env.sup.Start(rec.ID)
	done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "idle" }, "legacy omp idle")
	if done.Result != ompResult || done.Turn != 1 {
		t.Fatalf("legacy omp worker = %+v", done)
	}
	inv := env.readInvocation()
	for _, arg := range inv.Args {
		if arg == "--model" || arg == "--thinking" {
			t.Fatalf("legacy record passed %q in %v", arg, inv.Args)
		}
	}
	wantPrompt := config.PromptForProfileID("good")
	if len(inv.Args) < 2 || inv.Args[len(inv.Args)-2] != "--append-system-prompt" ||
		!strings.Contains(inv.Args[len(inv.Args)-1], wantPrompt) {
		t.Fatalf("legacy omp args = %v, want prompt fallback", inv.Args)
	}
}

func TestOmpLaunchArgsLegacyRecordDoesNotPanic(t *testing.T) {
	sessionDir := t.TempDir()
	for _, profileID := range []string{"omp", "designer", "missing", ""} {
		rec := launchRec(t, profileID, "", "", "")
		args, err := buildOmpLaunchArgs(rec, sessionDir, rec.ProfilePrompt)
		if err != nil {
			t.Fatalf("legacy profile %q: %v", profileID, err)
		}
		want := []string{
			"--mode", "rpc", "--no-ui", "--cwd", rec.ProjectRoot,
			"--session-id", rec.SessionID, "--session-dir", sessionDir,
			"--append-system-prompt", config.PromptForProfileID("good"),
		}
		if !slices.Equal(args, want) {
			t.Fatalf("legacy profile %q args = %v\nwant %v", profileID, args, want)
		}
	}
	// A legacy profile can still launch with a frozen explicit model.
	rec := launchRec(t, "omp", "legacy-explicit", "", "")
	args, err := buildOmpLaunchArgs(rec, sessionDir, "legacy prompt")
	if err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(args, "--model") || slices.Contains(args, "@smol") {
		t.Fatalf("legacy explicit args = %v", args)
	}
}
