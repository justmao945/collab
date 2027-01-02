package agent

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"collab/node/internal/artifacts"
	"collab/node/internal/config"
	"collab/node/internal/model"
)

func assertArtifactsDir(t *testing.T, dir string) {
	t.Helper()
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		t.Fatalf("artifacts dir %q: info=%v err=%v", dir, info, err)
	}
	if info.Mode().Perm() != 0o700 {
		t.Fatalf("artifacts dir %q mode = %o, want 700", dir, info.Mode().Perm())
	}
}

func TestNativeWorkerArtifactsDirAndPromptNote(t *testing.T) {
	capture := &instructionCapture{}
	env := newAgentEnv(t, capture, "exact brief", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
	if done.Error != "" {
		t.Fatalf("worker error: %s", done.Error)
	}
	wantDir := filepath.Join(env.st.CanonicalDataDir(), "artifacts", env.id)
	assertArtifactsDir(t, wantDir)
	reqs := capture.requests()
	if len(reqs) != 1 || len(reqs[0].Messages) != 2 {
		t.Fatalf("requests = %+v", reqs)
	}
	system := reqs[0].Messages[0].Content
	note := artifacts.PromptNote(wantDir)
	if note == "" || !strings.Contains(system, note) {
		t.Fatalf("system prompt missing deliverables note %q: %s", note, system)
	}
}

func TestOmpWorkerArtifactsDirEnvironment(t *testing.T) {
	env := newOmpAgentEnv(t)
	t.Setenv("COLLAB_ARTIFACTS_DIR", "/parent/should/not/leak")
	rec := env.addOmpWorker("omp-artifacts", "normal brief")
	env.sup.Start(rec.ID)
	done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "idle" }, "omp idle")
	if done.Error != "" {
		t.Fatalf("omp worker error: %s", done.Error)
	}
	wantDir := filepath.Join(env.st.CanonicalDataDir(), "artifacts", rec.ID)
	assertArtifactsDir(t, wantDir)
	inv := env.readInvocation()
	var values []string
	for _, kv := range inv.Env {
		if value, ok := strings.CutPrefix(kv, "COLLAB_ARTIFACTS_DIR="); ok {
			values = append(values, value)
		}
		if strings.Contains(kv, "fake-env-provider-key") || strings.HasPrefix(kv, "OPENCODE_GO_API_KEY=") ||
			strings.Contains(kv, "fake-opencode") || strings.Contains(kv, "fake-kimi") {
			t.Fatalf("omp child env leaked provider key: %q", kv)
		}
	}
	if len(values) != 1 || values[0] != wantDir {
		t.Fatalf("COLLAB_ARTIFACTS_DIR values = %v, want [%q]", values, wantDir)
	}
}
