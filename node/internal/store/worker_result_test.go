package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWorkerResultDigestFromLegacyJSONLWithoutResult(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}
	// A legacy snapshot without a "result" field (older task JSONL).
	payload := map[string]any{
		"version":   1,
		"timestamp": "2026-01-01T00:00:00Z",
		"worker": map[string]any{
			"id": "w-legacy", "projectId": "proj", "profileId": "good", "profileRevision": 2,
			"name": "legacy", "title": "Legacy task", "modelAlias": "deepseek-v4.1-flash", "modelName": "DeepSeek V4.1 Flash",
			"effort": "high", "brief": "brief", "status": "idle",
			"createdAt": "2026-01-01T00:00:00Z", "updatedAt": "2026-01-01T00:00:01Z",
			"finishedAt": "2026-01-01T00:00:02.5Z",
		},
	}
	line, err := marshalTaskEnvelope("snapshot", 1, "2026-01-01T00:00:02Z", payload)
	if err != nil {
		t.Fatal(err)
	}
	tasksDir := filepath.Join(env.dir, tasksDirName)
	if err := os.WriteFile(filepath.Join(tasksDir, "w-legacy.jsonl"), line, 0o600); err != nil {
		t.Fatal(err)
	}
	st, err := Open(env.dir)
	if err != nil {
		t.Fatalf("open with legacy task: %v", err)
	}
	defer st.Close()

	digest, err := st.WorkerResultDigest("w-legacy")
	if err != nil {
		t.Fatalf("digest: %v", err)
	}
	if digest.Status != "idle" || digest.Title != "Legacy task" || digest.Result != "" || digest.FinishedAt != "2026-01-01T00:00:02Z" {
		t.Fatalf("digest=%+v", digest)
	}
	if digest.ChangedPaths == nil || len(digest.ChangedPaths) != 0 {
		t.Fatalf("changedPaths=%#v", digest.ChangedPaths)
	}
	if digest.TestEvidenceCount != 0 || digest.RequestID != "" {
		t.Fatalf("digest=%+v", digest)
	}
}

func TestTaskSnapshotMissingTitleFailsClosed(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}
	payload := map[string]any{
		"version":   1,
		"timestamp": "2026-01-01T00:00:00Z",
		"worker": map[string]any{
			"id": "w-notitle", "status": "idle",
		},
	}
	line, err := marshalTaskEnvelope("snapshot", 1, "2026-01-01T00:00:00Z", payload)
	if err != nil {
		t.Fatal(err)
	}
	tasksDir := filepath.Join(env.dir, tasksDirName)
	if err := os.WriteFile(filepath.Join(tasksDir, "w-notitle.jsonl"), line, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "invalid worker title") {
		t.Fatalf("missing title open err = %v", err)
	}
}

func TestWorkerResultDigestNotFoundAndNonTerminal(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	if _, err := env.st.WorkerResultDigest("missing"); err != ErrNotFound {
		t.Fatalf("missing digest err=%v", err)
	}
	env.createWorker("w-queued", "queued", "brief")
	if _, err := env.st.WorkerResultDigest("w-queued"); err != ErrWorkerNotFinished {
		t.Fatalf("queued digest err=%v", err)
	}

	rec := testWorkerRecord("w-result", "idle", "brief")
	rec.Result = strings.Repeat("x", MaxResultDigestBytes+100)
	rec.Error = "failed at token=secret123"
	rec.ChangedPaths = []string{"/abs/../x", "a", "b"}
	rec.TestEvidence = []string{"test"}
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	// Rejecting active workers above means only terminal records reach here.
	digest, err := env.st.WorkerResultDigest("w-result")
	if err != nil {
		t.Fatal(err)
	}
	if len(digest.Result) > MaxResultDigestBytes || !strings.HasSuffix(digest.Result, resultTruncatedMark) {
		t.Fatalf("result len=%d", len(digest.Result))
	}
	if digest.TestEvidenceCount != 1 || len(digest.ChangedPaths) != 3 {
		t.Fatalf("digest=%+v", digest)
	}
	// Error redaction is applied.
	raw, _ := json.Marshal(digest)
	if strings.Contains(string(raw), "secret123") {
		t.Fatalf("digest leaked secret: %s", raw)
	}
}
