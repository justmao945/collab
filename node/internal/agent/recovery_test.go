package agent

import (
	"os"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func waitRuntimeGone(t *testing.T, sup *Supervisor) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		sup.mu.Lock()
		n := len(sup.workers)
		sup.mu.Unlock()
		if n == 0 {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("runtime goroutine did not exit after simulated crash")
}

func recoverEnv(t *testing.T, env *agentEnv, streamer provider.Streamer) []model.Worker {
	t.Helper()
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil {
		t.Fatalf("PlanWorkerRecovery: %v", err)
	}
	sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	if err := sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	env.sup = sup
	return changed
}

func waitWorkerByID(t *testing.T, st *store.Store, id string, pred func(model.Worker) bool, what string) model.Worker {
	t.Helper()
	deadline := time.Now().Add(8 * time.Second)
	var last model.Worker
	for time.Now().Before(deadline) {
		rec, err := st.GetWorker(id)
		if err != nil {
			t.Fatal(err)
		}
		last = rec.Worker
		if pred(last) {
			return last
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s; last=%+v", what, last)
	return last
}

func addWorker(t *testing.T, env *agentEnv, id, status, brief string) model.WorkerRecord {
	t.Helper()
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: id, ProjectID: "proj", ProfileID: "profile", ProfileRevision: 1,
			Name: id, Title: "Recovery task", ModelAlias: "ds", ModelName: "DeepSeek", Effort: "high",
			Brief: brief, Status: status, CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProfilePrompt: "Be exact.", SessionID: "session-" + id,
		Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatalf("create extra worker %s: %v", id, err)
	}
	return rec
}

func readFileString(t *testing.T, path string) string {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(raw)
}
