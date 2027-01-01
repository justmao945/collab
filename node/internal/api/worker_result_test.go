package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"collab/node/internal/model"
)

func terminalWorkerRecord(id, status, result, errMsg string) model.WorkerRecord {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	return model.WorkerRecord{
		Worker: model.Worker{
			ID: id, ProjectID: "demo", ProfileID: "small", ProfileRevision: 2,
			Name: id, Title: "Result task", ModelAlias: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash",
			Effort: "low", Brief: "brief", Status: status, CreatedAt: now, UpdatedAt: now,
			FinishedAt: now, Result: result, Error: errMsg,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
	}
}

func createTerminalWorker(t *testing.T, env *apiEnv, rec model.WorkerRecord) {
	t.Helper()
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatalf("CreateWorker(%s): %v", rec.ID, err)
	}
}

func TestWorkerResultDigest(t *testing.T) {
	env := newAPIEnv(t)
	paths := make([]string, 0, 80)
	for i := range 80 {
		paths = append(paths, "file-"+strings.Repeat("x", i%5)+string(rune('a'+i%26))+".go")
	}
	rec := terminalWorkerRecord("w-done", "idle", "all tests pass", "")
	rec.ChangedPaths = paths
	rec.TestEvidence = []string{"make test", "make smoke"}
	createTerminalWorker(t, env, rec)

	status, raw := env.do(http.MethodGet, "/v1/workers/w-done/result", nil, env.token)
	if status != 200 {
		t.Fatalf("result status=%d body=%s", status, raw)
	}
	out := decodeBody[map[string]any](t, raw)
	if out["workerId"] != "w-done" || out["title"] != "Result task" || out["status"] != "idle" || out["result"] != "all tests pass" {
		t.Fatalf("result body=%s", raw)
	}
	if out["error"] != "" {
		t.Fatalf("unexpected error field: %s", raw)
	}
	if _, err := time.Parse(time.RFC3339, out["finishedAt"].(string)); err != nil {
		t.Fatalf("finishedAt=%v err=%v", out["finishedAt"], err)
	}
	changed, ok := out["changedPaths"].([]any)
	if !ok || len(changed) != 64 {
		t.Fatalf("changedPaths len=%d ok=%v", len(changed), ok)
	}
	evidence, ok := out["testEvidence"].(map[string]any)
	if !ok || evidence["count"].(float64) != 2 {
		t.Fatalf("testEvidence=%v", out["testEvidence"])
	}
	if _, has := out["requestId"]; !has {
		t.Fatalf("missing requestId: %s", raw)
	}

	// Creation requestId is echoed when the Worker was created via the
	// idempotent create path.
	rec2 := terminalWorkerRecord("w-created", "idle", "done", "")
	if _, _, err := env.st.BeginIdempotency("create-req-1", "worker.create", "hash1", ""); err != nil {
		t.Fatal(err)
	}
	if err := env.st.CreateWorkerIdempotent(&rec2, "create-req-1", 201, []byte(`{"ok":true}`)); err != nil {
		t.Fatal(err)
	}
	status, raw = env.do(http.MethodGet, "/v1/workers/w-created/result", nil, env.token)
	if status != 200 {
		t.Fatalf("created result status=%d body=%s", status, raw)
	}
	out = decodeBody[map[string]any](t, raw)
	if out["requestId"] != "create-req-1" {
		t.Fatalf("requestId=%v raw=%s", out["requestId"], raw)
	}
}

func TestWorkerResultTruncationAndErrors(t *testing.T) {
	env := newAPIEnv(t)
	long := strings.Repeat("é", 5000) // 10 KiB of multibyte UTF-8
	createTerminalWorker(t, env, terminalWorkerRecord("w-long", "idle", long, ""))

	status, raw := env.do(http.MethodGet, "/v1/workers/w-long/result", nil, env.token)
	if status != 200 {
		t.Fatalf("long result status=%d body=%s", status, raw)
	}
	out := decodeBody[map[string]any](t, raw)
	result := out["result"].(string)
	if len(result) > 8192 || !strings.HasSuffix(result, "…[truncated]") {
		t.Fatalf("long result len=%d suffix=%q", len(result), result[len(result)-20:])
	}
	if !utf8Valid(result) {
		t.Fatalf("truncated result is not valid UTF-8")
	}

	// Failed Worker: empty result plus bounded error.
	failed := terminalWorkerRecord("w-fail", "failed", "", "boom "+strings.Repeat("z", 2000))
	createTerminalWorker(t, env, failed)
	status, raw = env.do(http.MethodGet, "/v1/workers/w-fail/result", nil, env.token)
	if status != 200 {
		t.Fatalf("failed result status=%d body=%s", status, raw)
	}
	out = decodeBody[map[string]any](t, raw)
	if out["result"] != "" || out["status"] != "failed" {
		t.Fatalf("failed result body=%s", raw)
	}
	errStr := out["error"].(string)
	if errStr == "" || len(errStr) > 1000 || !strings.HasPrefix(errStr, "boom ") {
		t.Fatalf("failed error len=%d value=%q", len(errStr), errStr)
	}

	// Non-terminal Worker is 409.
	queued := terminalWorkerRecord("w-queued", "queued", "", "")
	queued.FinishedAt = ""
	createTerminalWorker(t, env, queued)
	status, raw = env.do(http.MethodGet, "/v1/workers/w-queued/result", nil, env.token)
	if status != 409 || !strings.Contains(string(raw), `"worker_not_finished"`) {
		t.Fatalf("queued result status=%d body=%s", status, raw)
	}

	// Unknown Worker 404; unknown subroute 404; wrong method 405.
	if status, raw := env.do(http.MethodGet, "/v1/workers/missing/result", nil, env.token); status != 404 {
		t.Fatalf("missing result status=%d body=%s", status, raw)
	}
	if status, _ := env.do(http.MethodPost, "/v1/workers/w-done/result", map[string]any{}, env.token); status != 405 {
		t.Fatalf("POST result status=%d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/workers/w-done/other", nil, env.token); status != 404 && status != 405 {
		t.Fatalf("unknown subroute status=%d", status)
	}

	// Unpaired device is rejected like other routes.
	if status, _ := env.do(http.MethodGet, "/v1/workers/w-long/result", nil, ""); status != 401 {
		t.Fatalf("unauthenticated result status=%d", status)
	}
}

func TestWorkerResultJSONKeysBounded(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-shape", "idle", "ok", ""))
	status, raw := env.do(http.MethodGet, "/v1/workers/w-shape/result", nil, env.token)
	if status != 200 {
		t.Fatalf("status=%d", status)
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(raw, &obj); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"requestId", "workerId", "title", "status", "result", "changedPaths", "testEvidence", "error", "finishedAt"} {
		if _, ok := obj[key]; !ok {
			t.Fatalf("missing key %q in %s", key, raw)
		}
	}
	if string(obj["changedPaths"]) != "[]" {
		t.Fatalf("changedPaths=%s", obj["changedPaths"])
	}
}

func utf8Valid(s string) bool {
	for _, r := range s {
		if r == '\uFFFD' {
			return false
		}
	}
	return true
}
