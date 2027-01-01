package store

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

func TestBootstrapLockLegacyAndConfigValidation(t *testing.T) {
	home := filepath.Join(t.TempDir(), "home")
	if err := os.MkdirAll(home, 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HOME", home)
	dir := filepath.Join(home, ".local", "share", "collab")
	st, err := Open(dir)
	if err != nil {
		t.Fatalf("first Open: %v", err)
	}
	cfg := st.Config()
	if cfg.NodeID == "" || cfg.NodeName == "" || cfg.Listen != config.DefaultDeviceListen || len(cfg.Projects) != 1 {
		t.Fatalf("bootstrap config = %+v", cfg)
	}
	if info, _ := os.Stat(dir); info.Mode().Perm() != 0o700 {
		t.Fatalf("dataDir mode = %v", info.Mode().Perm())
	}
	if info, _ := os.Stat(filepath.Join(dir, "node.lock")); info.Mode().Perm() != 0o600 {
		t.Fatalf("node.lock mode = %v", info.Mode().Perm())
	}
	if _, err := Open(dir); err == nil || !strings.Contains(err.Error(), "already") && !strings.Contains(err.Error(), "owns") {
		t.Fatalf("second Open while locked err = %v", err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	for _, tmp := range []string{".config.tmp-stale", ".tmp-devices.json-stale"} {
		if err := os.WriteFile(filepath.Join(dir, tmp), []byte("stale"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	st, err = Open(dir)
	if err != nil {
		t.Fatalf("reopen after close: %v", err)
	}
	for _, tmp := range []string{".config.tmp-stale", ".tmp-devices.json-stale"} {
		if _, err := os.Stat(filepath.Join(dir, tmp)); !os.IsNotExist(err) {
			t.Fatalf("stale dataDir temp %s not cleaned: %v", tmp, err)
		}
	}
	if st.NodeID() != cfg.NodeID {
		t.Fatalf("nodeId changed: %s vs %s", st.NodeID(), cfg.NodeID)
	}
	_ = st.Close()

	for _, artifact := range []string{"collab.db", "collab.db-wal", "credentials.key", "provider_credentials.json"} {
		legacyDir := filepath.Join(t.TempDir(), "legacy")
		if err := os.MkdirAll(legacyDir, 0o700); err != nil {
			t.Fatal(err)
		}
		legacyPath := filepath.Join(legacyDir, artifact)
		if err := os.WriteFile(legacyPath, []byte("old"), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := Open(legacyDir); err == nil || !strings.Contains(err.Error(), "fresh dataDir") {
			t.Fatalf("legacy artifact %s err = %v", artifact, err)
		}
		if _, err := os.Stat(legacyPath); err != nil {
			t.Fatalf("legacy artifact %s was deleted: %v", artifact, err)
		}
	}
}

func TestHistoricalDesignerWorkerSnapshotLoads(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := testWorkerRecord("w-designer-history", "idle", "historical designer task")
	rec.ProfileID = "designer"
	rec.ProfileName = "Designer"
	rec.ProfileRevision = 1
	rec.ModelAlias = "k3.1-pro"
	rec.ModelName = "Kimi K3.1 Pro"
	rec.Effort = "max"
	rec.Provider = "kimi-code"
	rec.ModelID = "k3.1-pro"
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatalf("write historical snapshot: %v", err)
	}
	st := env.reopen()
	summaries, _, err := st.ListWorkerSummaries(false, "", 10)
	if err != nil || len(summaries) != 1 {
		t.Fatalf("historical summaries = %+v err=%v", summaries, err)
	}
	got := summaries[0]
	if got.ID != "w-designer-history" || got.ProfileID != "designer" || got.ProfileName != "Designer" ||
		got.ProfileRevision != 1 || got.ModelAlias != "k3.1-pro" || got.ModelName != "Kimi K3.1 Pro" ||
		got.Effort != "max" || got.Status != "idle" {
		t.Fatalf("historical designer summary = %+v", got)
	}
}

func TestHistoricalRemovedProfilesRemainReadable(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	removed := []struct {
		id, name, alias, modelName, provider, modelID, effort string
		revision                                              int
	}{
		{"task", "General Worker", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "opencode-go", "deepseek-v4.1-flash", "max", 1},
		{"task-kimi", "General Worker (Kimi K3.2 Flash)", "k3.2-flash", "Kimi K3.2 Flash", "kimi-code", "k3.2-flash", "high", 1},
		{"omp", "omp Worker", "omp", "omp default", "omp", "", "", 1},
	}
	for i, tc := range removed {
		rec := testWorkerRecord("w-removed-"+tc.id, "idle", "historical brief")
		rec.ID = fmt.Sprintf("w-removed-%d", i)
		rec.ProfileID = tc.id
		rec.ProfileName = tc.name
		rec.ProfileRevision = tc.revision
		rec.ModelAlias = tc.alias
		rec.ModelName = tc.modelName
		rec.Provider = tc.provider
		rec.ModelID = tc.modelID
		rec.Effort = tc.effort
		if tc.id == "omp" {
			rec.Executor = "omp"
		}
		if err := env.st.CreateWorker(&rec); err != nil {
			t.Fatalf("write historical %s: %v", tc.id, err)
		}
	}
	st := env.reopen()
	summaries, _, err := st.ListWorkerSummaries(false, "", 10)
	if err != nil || len(summaries) != len(removed) {
		t.Fatalf("historical summaries = %+v err=%v", summaries, err)
	}
	byID := map[string]model.WorkerSummary{}
	for _, summary := range summaries {
		byID[summary.ProfileID] = summary
	}
	for _, tc := range removed {
		got, ok := byID[tc.id]
		if !ok {
			t.Fatalf("historical %s summary missing: %+v", tc.id, summaries)
		}
		if got.ProfileID != tc.id || got.ProfileName != tc.name || got.ProfileRevision != tc.revision ||
			got.ModelAlias != tc.alias || got.ModelName != tc.modelName || got.Effort != tc.effort {
			t.Fatalf("historical %s summary = %+v", tc.id, got)
		}
	}
}

func TestWorkerStatusContractRejectsDead(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := testWorkerRecord("w-invalid-dead", "dead", "invalid status")
	if err := env.st.CreateWorker(&rec); err == nil || !strings.Contains(err.Error(), "invalid worker status") {
		t.Fatalf("dead worker status err = %v", err)
	}
	valid := env.createWorker("w-valid-for-dead", "queued", "valid status")
	valid.Status = "dead"
	if err := env.st.UpdateWorker(&valid); err == nil || !strings.Contains(err.Error(), "invalid worker status") {
		t.Fatalf("dead worker update err = %v", err)
	}
}

func TestActiveRootConflictTerminalHistory(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	env.createWorker("w-run", "running", "execute")
	runRec := model.WorkerRecord{Worker: model.Worker{ID: "w-run", Title: "Run task"}}
	if _, err := env.st.StartWorker(&runRec, initialMessages("execute")); err != nil {
		t.Fatalf("StartWorker: %v", err)
	}
	_ = env.st.Close()

	// Changing the configured root while an active Worker has the old frozen
	// root must fail startup, preserving the existing task file.
	other := filepath.Join(env.base, "other-project")
	if err := os.MkdirAll(other, 0o700); err != nil {
		t.Fatal(err)
	}
	badCfg := env.cfg
	badCfg.Projects = []config.ProjectConfig{{ID: "proj", Root: other}}
	rewriteTestConfig(t, env.dir, badCfg)
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "frozen project root") {
		t.Fatalf("root conflict err = %v", err)
	}
	removed := env.cfg
	removed.Projects = []config.ProjectConfig{}
	rewriteTestConfig(t, env.dir, removed)
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "missing from config") {
		t.Fatalf("missing active project err = %v", err)
	}
	rewriteTestConfig(t, env.dir, env.cfg)

	st, err := Open(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	env.st = st
	rec, err := st.GetWorker("w-run")
	if err != nil {
		t.Fatal(err)
	}
	if rec.Status != "running" {
		t.Fatalf("worker status = %s", rec.Status)
	}
	rec.Status = "idle"
	rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	if err := st.UpdateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	_ = st.Close()

	// Terminal history may reference a deleted workspace using frozen metadata.
	removed2 := env.cfg
	removed2.Projects = []config.ProjectConfig{}
	rewriteTestConfig(t, env.dir, removed2)
	st, err = Open(env.dir)
	if err != nil {
		t.Fatalf("terminal history blocked deletion: %v", err)
	}
	env.st = st
	summaries, _, err := st.ListWorkerSummaries(false, "", 10)
	if err != nil || len(summaries) != 1 || summaries[0].ProjectID != "proj" || summaries[0].ProjectName != "project" {
		t.Fatalf("frozen history summary = %+v err=%v", summaries, err)
	}
}

func TestTaskJournalTornTailGarbageCompaction(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := env.createWorker("w-task", "queued", "brief")
	started, err := env.st.StartWorker(&rec, initialMessages("brief"))
	if err != nil || !started {
		t.Fatalf("StartWorker started=%v err=%v", started, err)
	}
	path := filepath.Join(env.dir, "tasks", "w-task.jsonl")
	cleanInfo, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	// Append an unterminated torn tail; reopen truncates only that tail.
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteString(`{"v":1,"kind":"batch"`); err != nil {
		t.Fatal(err)
	}
	f.Close()
	st := env.reopen()
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := os.ReadFile(path)
	if before.Size() != cleanInfo.Size() || !strings.HasSuffix(string(raw), "\n") {
		t.Fatalf("torn tail not truncated to %d bytes: size=%d", cleanInfo.Size(), before.Size())
	}
	if _, err := st.GetWorkerContext("w-task"); err != nil {
		t.Fatalf("context lost after torn tail recovery: %v", err)
	}
	// A newline-terminated garbage record must fail startup closed.
	f, _ = os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0o600)
	_, _ = f.WriteString("garbage\n")
	f.Close()
	_ = st.Close()
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "task") {
		t.Fatalf("newline-terminated garbage err = %v", err)
	}
	// Restore a clean file from the committed prefix, then trigger compaction.
	_ = os.Truncate(path, before.Size())
	st, err = Open(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	env.st = st
	for i := 0; i < 70; i++ {
		r, err := st.GetWorker("w-task")
		if err != nil {
			t.Fatal(err)
		}
		r.CurrentActivity = "Thinking"
		if err := st.UpdateWorker(&r); err != nil {
			t.Fatal(err)
		}
	}
	rawAfter, _ := os.ReadFile(path)
	lines := strings.Count(string(rawAfter), "\n")
	if lines >= 20 {
		t.Fatalf("compaction did not fold journal tail; lines=%d bytes=%d", lines, len(rawAfter))
	}
	firstRaw, _ := os.ReadFile(path)
	firstLine := strings.SplitN(string(firstRaw), "\n", 2)[0]
	var firstEnv taskEnvelope
	if err := json.Unmarshal([]byte(firstLine), &firstEnv); err != nil || firstEnv.Kind != "snapshot" || firstEnv.Seq < 60 {
		t.Fatalf("compacted file leading snapshot = kind=%s seq=%d err=%v", firstEnv.Kind, firstEnv.Seq, err)
	}
	// Compaction crash before rename keeps the old file valid.
	st2 := env.reopen()
	st2.testHook = func(stage string) error {
		if stage == "before_compact_rename" {
			return errors.New("injected compact crash")
		}
		return nil
	}
	if err := st2.compactTaskLocked(st2.tasks["w-task"]); err == nil {
		t.Fatal("compact hook did not fail")
	}
	st2.testHook = nil
	st2 = env.reopen()
	if _, err := st2.GetWorker("w-task"); err != nil {
		t.Fatalf("worker lost after compact crash: %v", err)
	}
}

func TestTaskChecksumAndSequenceCorruption(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	env.createWorker("w-bad", "queued", "x")
	path := filepath.Join(env.dir, "tasks", "w-bad.jsonl")
	raw, _ := os.ReadFile(path)
	lines := strings.Split(strings.TrimSuffix(string(raw), "\n"), "\n")
	if len(lines) != 1 {
		t.Fatalf("expected snapshot line, got %d", len(lines))
	}
	var envl taskEnvelope
	if err := json.Unmarshal([]byte(lines[0]), &envl); err != nil {
		t.Fatal(err)
	}
	var snap taskSnapshot
	if err := json.Unmarshal(envl.Payload, &snap); err != nil {
		t.Fatal(err)
	}
	// Write a batch with a bad checksum and newline.
	bad := envl
	bad.Kind = "batch"
	bad.Seq = 2
	bad.SHA256 = strings.Repeat("0", 64)
	bad.Payload = json.RawMessage(`{"ops":[{"op":"context.delete"}]}`)
	badRaw, _ := json.Marshal(bad)
	if err := os.WriteFile(path, append(raw, append(badRaw, '\n')...), 0o600); err != nil {
		t.Fatal(err)
	}
	_ = env.st.Close()
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "checksum") {
		t.Fatalf("bad checksum err = %v", err)
	}
}

func TestIdempotencyReplayAndDuplicateAcrossTasks(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	if _, exists, err := env.st.BeginIdempotency("create-1", "worker.create", "hash-create", ""); err != nil || exists {
		t.Fatalf("Begin create = exists=%v err=%v", exists, err)
	}
	rec := testWorkerRecord("w-idem", "queued", "brief")
	response := []byte(`{"id":"w-idem","status":"queued"}`)
	if err := env.st.CreateWorkerIdempotent(&rec, "create-1", 201, response); err != nil {
		t.Fatal(err)
	}
	got, err := env.st.GetIdempotency("create-1")
	if err != nil || !got.Completed || got.StatusCode != 201 || string(got.Response) != string(response) {
		t.Fatalf("idempotency = %+v err=%v", got, err)
	}
	started, err := env.st.StartWorker(&rec, initialMessages("brief"))
	if err != nil || !started {
		t.Fatalf("start err=%v started=%v", err, started)
	}
	if _, exists, err := env.st.BeginIdempotency("steer-1", "worker.steer:w-idem", "hash-steer", "w-idem"); err != nil || exists {
		t.Fatalf("Begin steer = exists=%v err=%v", exists, err)
	}
	_, reply, err := env.st.AcceptWorkerSteerIdempotent("steer-1", "w-idem", "change")
	if err != nil || len(reply) == 0 {
		t.Fatalf("AcceptSteerIdempotent reply=%s err=%v", reply, err)
	}
	st := env.reopen()
	got, err = st.GetIdempotency("steer-1")
	if err != nil || !got.Completed || string(got.Response) != string(reply) {
		t.Fatalf("replayed steer idempotency = %+v err=%v", got, err)
	}
	existing, exists, err := st.BeginIdempotency("steer-1", "worker.steer:w-idem", "hash-steer", "w-idem")
	if err != nil || !exists || !existing.Completed || string(existing.Response) != string(reply) {
		t.Fatalf("Begin existing = %+v exists=%v err=%v", existing, exists, err)
	}
	if _, exists, _ := st.BeginIdempotency("steer-1", "worker.steer:other", "different", "other"); !exists {
		t.Fatal("existing idempotency not returned for conflict check")
	}
	// Pending reservations are process-memory only and disappear on restart.
	_, exists, err = st.BeginIdempotency("pending-only", "worker.steer:w-idem", "hash-p", "w-idem")
	if err != nil || exists {
		t.Fatalf("pending reserve = exists=%v err=%v", exists, err)
	}
	st = env.reopen()
	if _, err := st.GetIdempotency("pending-only"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("pending survived restart: %v", err)
	}
	// Duplicate requestId across task files fails startup closed.
	env.createWorker("w-second", "queued", "second")
	path := filepath.Join(env.dir, "tasks", "w-second.jsonl")
	raw, _ := os.ReadFile(path)
	var envl taskEnvelope
	if err := json.Unmarshal([]byte(strings.Split(string(raw), "\n")[0]), &envl); err != nil {
		t.Fatal(err)
	}
	var snap taskSnapshot
	if err := json.Unmarshal(envl.Payload, &snap); err != nil {
		t.Fatal(err)
	}
	snap.Idempotency = []taskIdempotency{{RequestID: "create-1", Action: "worker.create", RequestHash: "hash-create", StatusCode: 201, Response: `{"id":"x"}`, CreatedAt: nowUTC()}}
	line, err := marshalTaskEnvelope("snapshot", 1, nowUTC(), snap)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, line, 0o600); err != nil {
		t.Fatal(err)
	}
	_ = st.Close()
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "duplicate requestId") {
		t.Fatalf("cross-task duplicate requestId err = %v", err)
	}
}

func TestSafeToolRecoveryAndCompactionRemovesContent(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := env.createWorker("w-tool", "queued", "secret brief content")
	if ok, err := env.st.StartWorker(&rec, initialMessages("secret brief content")); err != nil || !ok {
		t.Fatalf("start = %v err=%v", ok, err)
	}
	assistant := model.ContextMessage{Role: "assistant", ToolCalls: []model.ContextToolCall{{ID: "call-1", Type: "function", Function: model.ContextToolFunction{Name: "bash", Arguments: `{"command":"printf x >> side-effect","note":"args-secret"}`}}}}
	if _, _, err := env.st.CommitAssistantRound("w-tool", assistant, 10, 5, 0, true, 100); err != nil {
		t.Fatal(err)
	}
	// Recompute latest assistant ordinal from context.
	ctx, err := env.st.GetWorkerContext("w-tool")
	if err != nil {
		t.Fatal(err)
	}
	latest := len(ctx.Messages) - 1
	if _, err := env.st.MarkToolRunning("w-tool", latest, 0); err != nil {
		t.Fatalf("MarkToolRunning: %v", err)
	}
	st := env.reopen()
	changed, err := st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" || changed[0].Error != model.UnknownToolError("bash") {
		t.Fatalf("recovery plan = %+v err=%v", changed, err)
	}
	if _, err := st.GetWorkerContext("w-tool"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("interrupted context should be removed: %v", err)
	}
	raw, _ := os.ReadFile(filepath.Join(env.dir, "tasks", "w-tool.jsonl"))
	if strings.Contains(string(raw), "system prompt") || strings.Contains(string(raw), "args-secret") {
		t.Fatalf("terminal compaction retained context/message content: %s", raw)
	}
	if !strings.Contains(string(raw), `"toolName":"bash"`) || !strings.Contains(string(raw), `"state":"unknown"`) {
		t.Fatalf("unknown tool diagnostic not retained in task file: %s", raw)
	}
}
