package api

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/node/internal/model"
)

var allowedSummaryKeys = map[string]bool{
	"id": true, "name": true, "title": true, "projectId": true, "projectName": true,
	"profileId": true, "profileName": true, "profileRevision": true,
	"tier": true, "executor": true, "phase": true,
	"modelAlias": true, "modelName": true, "effort": true, "status": true,
	"createdAt": true, "updatedAt": true, "startedAt": true, "finishedAt": true,
	"elapsedMs": true, "turn": true, "currentActivity": true, "error": true,
	"usage": true, "counts": true,
	"toolLatencyMs": true, "retries": true, "failureClass": true,
	"imagesDropped": true, "costUsd": true, "todoCounts": true, "currentTodo": true,
}

func assertSummaryBoundary(t *testing.T, raw []byte) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatalf("summary JSON %s: %v", raw, err)
	}
	for k := range m {
		if !allowedSummaryKeys[k] {
			t.Fatalf("summary contains forbidden field %q: %s", k, raw)
		}
	}
	counts, ok := m["counts"].(map[string]any)
	if !ok || len(counts) != 3 {
		t.Fatalf("counts = %v", m["counts"])
	}
	if _, ok := counts["changedFiles"].(float64); !ok {
		t.Fatalf("changedFiles not numeric: %v", counts)
	}
	if _, ok := counts["testEvidence"].(float64); !ok {
		t.Fatalf("testEvidence count not numeric: %v", counts)
	}
	if _, ok := counts["resourceCount"].(float64); !ok {
		t.Fatalf("resourceCount not numeric: %v", counts)
	}
	for _, key := range []string{"result", "brief", "prompt", "profilePrompt", "messages", "context", "reasoning", "toolOutput", "changedPaths", "projectRoot", "sessionId", "provider", "modelId"} {
		if strings.Contains(string(raw), `"`+key+`"`) {
			t.Fatalf("summary contains forbidden key %q: %s", key, raw)
		}
	}
	return m
}

func TestWorkerCreateValidationPrecheckSummaryAndPolling(t *testing.T) {
	noKeys := newAPIEnvWithKeys(t, map[string]string{"opencode-go": "", "kimi-code": "   "})
	status, raw := noKeys.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "r-precheck", "projectId": "demo", "profileId": "good", "title": "Precheck", "brief": "hello",
	}, noKeys.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("unconfigured provider create = %d %s", status, raw)
	}
	status, raw = noKeys.do(http.MethodGet, "/v1/providers", nil, noKeys.token)
	if status != 200 {
		t.Fatalf("empty provider status = %d %s", status, raw)
	}
	emptyProviders := decodeBody[struct {
		Providers []map[string]any `json:"providers"`
	}](t, raw)
	for _, p := range emptyProviders.Providers {
		want := p["id"] == "omp"
		if p["configured"] != want {
			t.Fatalf("provider %v configured=%v want %v", p["id"], p["configured"], want)
		}
	}
	status, raw = noKeys.do(http.MethodGet, "/v1/workers", nil, noKeys.token)
	if status != 200 {
		t.Fatalf("empty list status = %d", status)
	} else if strings.Contains(string(raw), "r-precheck") {
		t.Fatal("precheck failure created worker")
	}

	env := newAPIEnv(t)
	for name, extra := range map[string]map[string]any{
		"modelAlias":              {"modelAlias": "deepseek-v4.1-flash"},
		"contextThresholdPercent": {"contextThresholdPercent": 30},
		"provider":                {"provider": "kimi-code"},
		"modelId":                 {"modelId": "k3.1-pro"},
		"unknown":                 {"unexpected": true},
	} {
		body := map[string]any{"requestId": "r-" + name, "projectId": "demo", "profileId": "good", "title": "Validation", "brief": "hello"}
		for k, v := range extra {
			body[k] = v
		}
		if status, raw := env.do(http.MethodPost, "/v1/workers", body, env.token); status != 400 {
			t.Fatalf("%s field status = %d body=%s", name, status, raw)
		}
	}
	if status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "r-proj", "projectId": "missing", "profileId": "good", "title": "Missing project", "brief": "hello",
	}, env.token); status != 404 || !strings.Contains(string(raw), "project_not_found") {
		t.Fatalf("missing project = %d %s", status, raw)
	}
	if status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "r-agent", "projectId": "demo", "profileId": "missing", "title": "Missing profile", "brief": "hello",
	}, env.token); status != 404 || !strings.Contains(string(raw), "profile_not_found") {
		t.Fatalf("missing profile = %d %s", status, raw)
	}
	for _, removed := range []string{"designer", "task", "task-kimi", "omp"} {
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "r-removed-" + removed, "projectId": "demo", "profileId": removed, "title": "Removed profile", "brief": "hello",
		}, env.token)
		if status != 404 || !strings.Contains(string(raw), "profile_not_found") {
			t.Fatalf("removed %s profile = %d %s", removed, status, raw)
		}
	}

	brief := "Secret result detail\nTOP-SECRET-BRIEF-DETAIL"
	createBody := map[string]any{"requestId": "create-1", "projectId": "demo", "profileId": "good", "title": "Secret task", "brief": brief}
	status, raw = env.do(http.MethodPost, "/v1/workers", createBody, env.token)
	if status != 201 {
		t.Fatalf("create status=%d body=%s", status, raw)
	}
	created := assertSummaryBoundary(t, raw)
	if created["status"] != "queued" || created["title"] != "Secret task" || created["projectName"] != "project" || created["profileName"] != "Good Worker" ||
		created["profileRevision"].(float64) != 2 || created["modelName"] != "DeepSeek V4.1 Flash" || created["effort"] != "high" {
		t.Fatalf("created summary = %v", created)
	}
	if strings.Contains(string(raw), "TOP-SECRET-BRIEF-DETAIL") || strings.Contains(string(raw), "fake-opencode-secret-key") {
		t.Fatalf("create summary leaked content: %s", raw)
	}
	id := created["id"].(string)
	// Same requestId/body replays exact response.
	status, raw2 := env.do(http.MethodPost, "/v1/workers", createBody, env.token)
	if status != 201 || string(raw2) != string(raw) {
		t.Fatalf("idempotent replay status=%d body=%s", status, raw2)
	}
	// Same requestId/different body conflicts.
	diff := map[string]any{"requestId": "create-1", "projectId": "demo", "profileId": "good", "title": "Secret task", "brief": "different"}
	if status, raw := env.do(http.MethodPost, "/v1/workers", diff, env.token); status != 409 || !strings.Contains(string(raw), "request_id_conflict") {
		t.Fatalf("idempotency conflict = %d %s", status, raw)
	}

	done := env.waitWorker(id, "idle")
	assertSummaryBoundary(t, mustJSON(t, done))
	if done["result"] != nil || strings.Contains(mustJSONString(t, done), "TOP-SECRET-BRIEF-DETAIL") {
		t.Fatalf("detail leaked content: %v", done)
	}
	counts := done["counts"].(map[string]any)
	if counts["changedFiles"].(float64) != 0 || counts["testEvidence"].(float64) != 0 {
		t.Fatalf("unexpected counts: %v", counts)
	}
	usage := done["usage"].(map[string]any)
	if usage["inputTokens"] == nil || usage["outputTokens"] == nil || usage["cachedInputTokens"] == nil ||
		usage["requests"].(float64) != 1 || usage["contextTokens"].(float64) != 100 {
		t.Fatalf("usage = %v", usage)
	}
	if usage["contextWindow"] == nil || usage["outputTokensPerSecond"] == nil {
		t.Fatalf("expected real contextWindow/outputTokensPerSecond: %v", usage)
	}
	if done["finishedAt"] == nil || done["elapsedMs"].(float64) < 0 {
		t.Fatalf("timing summary = %v", done)
	}

	// NO_USAGE counts the successful round in requests but keeps token values null.
	status, raw = env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "create-2", "projectId": "demo", "profileId": "good", "title": "No usage task", "brief": "NO_USAGE display name\nsecond line",
	}, env.token)
	if status != 201 {
		t.Fatalf("create NO_USAGE = %d %s", status, raw)
	}
	id2 := decodeBody[map[string]any](t, raw)["id"].(string)
	done2 := env.waitWorker(id2, "idle")
	usage2 := done2["usage"].(map[string]any)
	if usage2["requests"] == nil || usage2["requests"].(float64) != 1 {
		t.Fatalf("NO_USAGE requests = %v, want 1", usage2["requests"])
	}
	for _, k := range []string{"contextTokens", "inputTokens", "outputTokens", "cachedInputTokens", "outputTokensPerSecond"} {
		if usage2[k] != nil {
			t.Fatalf("NO_USAGE %s = %v, want null", k, usage2[k])
		}
	}
	if usage2["contextWindow"] == nil {
		t.Fatalf("contextWindow should remain known: %v", usage2)
	}

	// Bounded list pagination, creation order, and no forbidden content.
	status, raw = env.do(http.MethodGet, "/v1/workers?limit=1", nil, env.token)
	if status != 200 {
		t.Fatalf("list limit status=%d body=%s", status, raw)
	}
	page := decodeBody[struct {
		Workers    []map[string]any `json:"workers"`
		NextCursor string           `json:"nextCursor"`
	}](t, raw)
	if len(page.Workers) != 1 || page.Workers[0]["id"] != id || page.NextCursor != id {
		t.Fatalf("page1 = %+v", page)
	}
	status, raw = env.do(http.MethodGet, "/v1/workers?limit=1&after="+id, nil, env.token)
	if status != 200 {
		t.Fatalf("page2 status=%d body=%s", status, raw)
	}
	page2 := decodeBody[struct {
		Workers    []map[string]any `json:"workers"`
		NextCursor string           `json:"nextCursor"`
	}](t, raw)
	if len(page2.Workers) != 1 || page2.Workers[0]["id"] != id2 || page2.NextCursor != "" {
		t.Fatalf("page2 = %+v", page2)
	}
	if status, _ := env.do(http.MethodGet, "/v1/workers?limit=999", nil, env.token); status != 400 {
		t.Fatalf("oversized limit status = %d", status)
	}

	// No task content or provider key in any daily diagnostic log.
	logsDir := filepath.Join(env.dataDir, "logs")
	entries, _ := os.ReadDir(logsDir)
	for _, e := range entries {
		logRaw, _ := os.ReadFile(filepath.Join(logsDir, e.Name()))
		for _, secret := range []string{"TOP-SECRET-BRIEF-DETAIL", "Result for:", "Secret result detail", "fake-opencode-secret-key"} {
			if strings.Contains(string(logRaw), secret) {
				t.Fatalf("log %s leaked %q: %s", e.Name(), secret, logRaw)
			}
		}
	}
}

func TestWorkerChangedFilesCountFromRealTools(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "write-1", "projectId": "demo", "profileId": "good", "title": "Write task", "brief": "Normal display title\nWRITE:src/written.txt",
	}, env.token)
	if status != 201 {
		t.Fatalf("create = %d %s", status, raw)
	}
	id := decodeBody[map[string]any](t, raw)["id"].(string)
	done := env.waitWorker(id, "idle")
	counts := done["counts"].(map[string]any)
	if counts["changedFiles"].(float64) != 1 || counts["testEvidence"].(float64) != 0 {
		t.Fatalf("real counts = %v", counts)
	}
	summaryRaw := mustJSON(t, done)
	if strings.Contains(string(summaryRaw), "src/written.txt") || strings.Contains(string(summaryRaw), "written by deterministic") {
		t.Fatalf("summary leaked path/tool output: %s", summaryRaw)
	}
}

func TestSteerAbortIdempotencyAndActivePolling(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "abort-create", "projectId": "demo", "profileId": "good", "title": "Abort task", "brief": "WAIT_ABORT active task",
	}, env.token)
	if status != 201 {
		t.Fatalf("create = %d %s", status, raw)
	}
	id := decodeBody[map[string]any](t, raw)["id"].(string)
	env.waitWorker(id, "running")

	status, raw = env.do(http.MethodGet, "/v1/workers?active=true", nil, env.token)
	if status != 200 || !strings.Contains(string(raw), `"id":"`+id+`"`) {
		t.Fatalf("active list = %d %s", status, raw)
	}
	status, raw = env.do(http.MethodGet, "/v1/projects", nil, env.token)
	if status != 200 || !strings.Contains(string(raw), `"activeWorkers":1`) {
		t.Fatalf("project active count = %d %s", status, raw)
	}

	steerBody := map[string]any{"requestId": "steer-1", "message": "change direction"}
	status, raw = env.do(http.MethodPost, "/v1/workers/"+id+"/steer", steerBody, env.token)
	if status != 200 {
		t.Fatalf("steer status=%d body=%s", status, raw)
	}
	assertSummaryBoundary(t, raw)
	status, raw2 := env.do(http.MethodPost, "/v1/workers/"+id+"/steer", steerBody, env.token)
	if status != 200 || string(raw2) != string(raw) {
		t.Fatalf("steer replay = %d %s", status, raw2)
	}
	if status, _ := env.do(http.MethodPost, "/v1/workers/"+id+"/steer", map[string]any{"requestId": "steer-1", "message": "different"}, env.token); status != 409 {
		t.Fatalf("steer conflict status = %d", status)
	}
	if status, _ := env.do(http.MethodPost, "/v1/workers/"+id+"/steer", map[string]any{"requestId": "steer-1", "message": "x", "extra": true}, env.token); status != 400 {
		t.Fatalf("steer unknown field status = %d", status)
	}
	status, raw = env.do(http.MethodPost, "/v1/workers/"+id+"/abort", map[string]any{"requestId": "abort-1"}, env.token)
	if status != 200 {
		t.Fatalf("abort status=%d body=%s", status, raw)
	}
	aborted := assertSummaryBoundary(t, raw)
	if aborted["status"] != "cancelled" || aborted["currentActivity"] != nil {
		t.Fatalf("aborted summary = %v", aborted)
	}
	status, raw2 = env.do(http.MethodPost, "/v1/workers/"+id+"/abort", map[string]any{"requestId": "abort-1"}, env.token)
	if status != 200 || string(raw2) != string(raw) {
		t.Fatalf("abort replay = %d %s", status, raw2)
	}
	status, raw = env.do(http.MethodGet, "/v1/workers?active=true", nil, env.token)
	if status != 200 || strings.Contains(string(raw), id) {
		t.Fatalf("active list after abort = %d %s", status, raw)
	}
	if status, _ := env.do(http.MethodPost, "/v1/workers/"+id+"/steer", map[string]any{"requestId": "steer-late", "message": "after"}, env.token); status != 409 {
		t.Fatalf("steer after abort status = %d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/workers/missing", nil, env.token); status != 404 {
		t.Fatalf("missing worker status = %d", status)
	}
}

func mustJSON(t *testing.T, v any) []byte {
	t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func mustJSONString(t *testing.T, v any) string {
	t.Helper()
	return string(mustJSON(t, v))
}

func TestWorkerSummaryCountsAreOnlyRealCounts(t *testing.T) {
	env := newAPIEnv(t)
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "summary-counts-worker", ProjectID: "demo", ProfileID: "good", ProfileRevision: 2,
			Name: "counts worker", Title: "Counts task", ModelAlias: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash",
			Effort: "high", Brief: "internal brief", Status: "idle", Turn: 1,
			CreatedAt: now, UpdatedAt: now, StartedAt: now, FinishedAt: now,
			Result:       "SECRET RESULT MUST NOT LEAK",
			Error:        "provider failed key=sk-secret-value-12345",
			ChangedPaths: []string{"a.go", "b.go", "a.go"},
			TestEvidence: []string{"go test ./...", "go vet ./..."},
		},
		ProjectName: "project", ProjectRoot: env.project, ProfileName: "Good Worker",
		ProfilePrompt: "SECRET PROMPT", SessionID: "session-secret", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
	if err := env.st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	status, raw := env.do(http.MethodGet, "/v1/workers/"+rec.ID, nil, env.token)
	if status != 200 {
		t.Fatalf("get summary = %d %s", status, raw)
	}
	summary := assertSummaryBoundary(t, raw)
	counts := summary["counts"].(map[string]any)
	if len(counts) != 3 || counts["changedFiles"].(float64) != 3 || counts["testEvidence"].(float64) != 2 || counts["resourceCount"].(float64) != 0 {
		t.Fatalf("counts = %v, want raw real lengths 3 and 2 and resourceCount 0", counts)
	}
	if _, ok := counts["passed"]; ok {
		t.Fatalf("fabricated pass count present: %v", counts)
	}
	if _, ok := counts["failed"]; ok {
		t.Fatalf("fabricated fail count present: %v", counts)
	}
	for _, secret := range []string{"SECRET RESULT", "SECRET PROMPT", "internal brief", "sk-secret-value-12345", "session-secret", "a.go", "go test ./...", "/home/alice"} {
		if strings.Contains(string(raw), secret) {
			t.Fatalf("summary leaked %q: %s", secret, raw)
		}
	}
}

func TestWorkerCreateTitleRequiredAndSummary(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "title-ok", "projectId": "demo", "profileId": "good",
		"title": "Fix login retry", "brief": "hello",
	}, env.token)
	if status != 201 {
		t.Fatalf("create with title = %d %s", status, raw)
	}
	created := assertSummaryBoundary(t, raw)
	if created["title"] != "Fix login retry" {
		t.Fatalf("created title = %v, want %q", created["title"], "Fix login retry")
	}
	id := created["id"].(string)
	status, raw = env.do(http.MethodGet, "/v1/workers/"+id, nil, env.token)
	if status != 200 {
		t.Fatalf("get worker = %d %s", status, raw)
	}
	if got := assertSummaryBoundary(t, raw); got["title"] != "Fix login retry" {
		t.Fatalf("detail title = %v, want %q", got["title"], "Fix login retry")
	}
	for i, title := range []any{"", strings.Repeat("a", 81)} {
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": fmt.Sprintf("title-bad-%d", i), "projectId": "demo", "profileId": "good",
			"title": title, "brief": "hello",
		}, env.token)
		if status != 400 || !strings.Contains(string(raw), `"invalid_request"`) {
			t.Fatalf("title %v = %d %s, want 400 invalid_request", title, status, raw)
		}
	}
}
