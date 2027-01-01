package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

type testStoreEnv struct {
	t       *testing.T
	base    string
	dir     string
	project string
	cfg     config.NodeConfig
	st      *Store
}

func newTestStoreEnv(t *testing.T, keys map[string]string) *testStoreEnv {
	t.Helper()
	base := t.TempDir()
	dir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	for _, p := range []string{dir, project, filepath.Join(project, "sub")} {
		if err := os.MkdirAll(p, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	if keys == nil {
		keys = map[string]string{"opencode-go": "fake-opencode-key", "kimi-code": "fake-kimi-key"}
	}
	cfg := writeTestConfig(t, dir, project, "127.0.0.1:7443", keys)
	st, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	env := &testStoreEnv{t: t, base: base, dir: dir, project: project, cfg: cfg, st: st}
	t.Cleanup(func() { _ = st.Close() })
	return env
}

func writeTestConfig(t *testing.T, dir, project, listen string, keys map[string]string) config.NodeConfig {
	t.Helper()
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: "test-node-id", NodeName: "test node",
		Listen: listen, Projects: []config.ProjectConfig{{ID: "proj", Root: project}},
		ProviderKeys: keys,
	}
	if err := config.ValidateNodeConfig(&cfg, dir); err != nil {
		t.Fatal(err)
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	return cfg
}

func rewriteTestConfig(t *testing.T, dir string, cfg config.NodeConfig) {
	t.Helper()
	if err := config.ValidateNodeConfig(&cfg, dir); err != nil {
		t.Fatal(err)
	}
	raw, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(filepath.Join(dir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
}

func testWorkerRecord(id, status, brief string) model.WorkerRecord {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	return model.WorkerRecord{
		Worker: model.Worker{
			ID: id, ProjectID: "proj", ProfileID: "good", ProfileRevision: 2,
			Name: id, Title: "Store test task", ModelAlias: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash",
			Effort: "high", Brief: brief, Status: status, CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProfileName: "Good Worker", ProfilePrompt: "Be exact.",
		SessionID: "session-" + id, Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
}

func (e *testStoreEnv) createWorker(id, status, brief string) model.WorkerRecord {
	e.t.Helper()
	rec := testWorkerRecord(id, status, brief)
	if err := e.st.CreateWorker(&rec); err != nil {
		e.t.Fatalf("CreateWorker(%s): %v", id, err)
	}
	return rec
}

func initialMessages(brief string) []model.ContextMessage {
	return []model.ContextMessage{
		{Role: "system", Content: "system prompt"},
		{Role: "user", Content: brief},
	}
}

func (e *testStoreEnv) reopen() *Store {
	e.t.Helper()
	if err := e.st.Close(); err != nil {
		e.t.Fatal(err)
	}
	st, err := Open(e.dir)
	if err != nil {
		e.t.Fatalf("reopen: %v", err)
	}
	e.st = st
	return st
}
