package api

import (
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/config"
)

func TestWorkerCreateModelOverrideFreezesSummaryAndIdempotency(t *testing.T) {
	env := newAPIEnv(t)
	body := map[string]any{
		"requestId": "override-1", "projectId": "demo", "profileId": "good",
		"title": "Override task", "brief": "hello",
		"model": "k3.1-pro", "effort": "max",
	}
	status, raw := env.do(http.MethodPost, "/v1/workers", body, env.token)
	if status != 201 {
		t.Fatalf("override create = %d %s", status, raw)
	}
	created := assertSummaryBoundary(t, raw)
	if created["profileId"] != "good" || created["modelAlias"] != "k3.1-pro" ||
		created["modelName"] != "Kimi K3.1 Pro" || created["effort"] != "max" {
		t.Fatalf("override summary = %v", created)
	}
	id := created["id"].(string)
	rec, err := env.st.GetWorker(id)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Provider != "kimi-code" || rec.ModelID != "k3.1-pro" || rec.Effort != "max" || rec.Worker.ContextWindow != 1048576 {
		t.Fatalf("frozen record = provider=%q modelId=%q effort=%q contextWindow=%d", rec.Provider, rec.ModelID, rec.Effort, rec.Worker.ContextWindow)
	}
	if rec.ContextThresholdPercent != config.DefaultContextCompactionPercent {
		t.Fatalf("contextThresholdPercent = %d, want %d", rec.ContextThresholdPercent, config.DefaultContextCompactionPercent)
	}
	// Local config.json must remain untouched by a request override.
	cfg, err := config.LoadNodeConfig(env.dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Agents != nil {
		t.Fatalf("request override wrote config agents block: %+v", cfg.Agents)
	}

	status, raw2 := env.do(http.MethodPost, "/v1/workers", body, env.token)
	if status != 201 || string(raw2) != string(raw) {
		t.Fatalf("override replay = %d %s", status, raw2)
	}
	conflict := map[string]any{
		"requestId": "override-1", "projectId": "demo", "profileId": "good",
		"title": "Override task", "brief": "hello",
		"model": "k3.1-pro", "effort": "low",
	}
	if status, raw := env.do(http.MethodPost, "/v1/workers", conflict, env.token); status != 409 || !strings.Contains(string(raw), "request_id_conflict") {
		t.Fatalf("override conflict = %d %s", status, raw)
	}
	env.waitWorker(id, "idle")
}

func TestWorkerCreateModelOverrideRejectsInvalidAndOmp(t *testing.T) {
	env := newAPIEnv(t)
	base := func() map[string]any {
		return map[string]any{"projectId": "demo", "title": "Bad override", "brief": "hello"}
	}
	cases := []struct {
		name  string
		extra map[string]any
	}{
		{"invalid alias", map[string]any{"profileId": "good", "model": "gpt-5"}},
		{"invalid effort", map[string]any{"profileId": "good", "effort": "medium"}},
		{"invalid effort for model", map[string]any{"profileId": "good", "model": "k3.2-flash", "effort": "xhigh"}},
		{"unknown provider field", map[string]any{"profileId": "good", "provider": "kimi-code"}},
		{"omp model", map[string]any{"profileId": "omp-good", "model": "k3.1-pro"}},
		{"omp effort", map[string]any{"profileId": "omp-good", "effort": "low"}},
	}
	for i, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body := base()
			body["requestId"] = "override-bad-" + string(rune('a'+i))
			for k, v := range tc.extra {
				body[k] = v
			}
			status, raw := env.do(http.MethodPost, "/v1/workers", body, env.token)
			if status != 400 || !strings.Contains(string(raw), `"invalid_request"`) {
				t.Fatalf("status = %d body=%s, want 400 invalid_request", status, raw)
			}
		})
	}
	status, raw := env.do(http.MethodGet, "/v1/workers", nil, env.token)
	if status != 200 {
		t.Fatalf("list = %d %s", status, raw)
	}
	listed := decodeBody[struct {
		Workers []map[string]any `json:"workers"`
	}](t, raw)
	if len(listed.Workers) != 0 {
		t.Fatalf("invalid overrides created workers: %v", listed.Workers)
	}
}

func TestWorkerCreateEffortOnlyOverrideAndProviderPrecheck(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "effort-only", "projectId": "demo", "profileId": "good",
		"title": "Effort only", "brief": "hello", "effort": "low",
	}, env.token)
	if status != 201 {
		t.Fatalf("effort-only create = %d %s", status, raw)
	}
	created := assertSummaryBoundary(t, raw)
	if created["modelAlias"] != "deepseek-v4.1-flash" || created["modelName"] != "DeepSeek V4.1 Flash" || created["effort"] != "low" {
		t.Fatalf("effort-only summary = %v", created)
	}
	rec, err := env.st.GetWorker(created["id"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if rec.Provider != "opencode-go" || rec.ModelID != "deepseek-v4.1-flash" || rec.Effort != "low" || rec.Worker.ContextWindow != 1000000 {
		t.Fatalf("effort-only record = provider=%q modelId=%q effort=%q contextWindow=%d", rec.Provider, rec.ModelID, rec.Effort, rec.Worker.ContextWindow)
	}

	// Only opencode-go is configured, so overriding to a kimi-code model must
	// pass validation and then fail the provider precheck with 409.
	onlyOpenCode := newAPIEnvWithKeys(t, map[string]string{"opencode-go": "fake-opencode-secret-key", "kimi-code": ""})
	status, raw = onlyOpenCode.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "missing-selected-key", "projectId": "demo", "profileId": "good",
		"title": "Missing selected key", "brief": "hello", "model": "k3.1-pro", "effort": "max",
	}, onlyOpenCode.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("missing selected provider key = %d %s", status, raw)
	}
	status, raw = onlyOpenCode.do(http.MethodGet, "/v1/workers", nil, onlyOpenCode.token)
	if status != 200 || strings.Contains(string(raw), "missing-selected-key") {
		t.Fatalf("precheck failure created worker: %d %s", status, raw)
	}
}

func TestWorkerCreateModelOverrideOutranksConfiguredTier(t *testing.T) {
	agents := &config.AgentsConfig{Builtin: &config.BuiltinAgentsConfig{
		Good: config.BuiltinTierConfig{Model: "k3.2-flash", Effort: "low"},
	}}
	env := newAPIEnvWithAgents(t, nil, agents)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "configured-tier", "projectId": "demo", "profileId": "good",
		"title": "Configured tier", "brief": "hello",
	}, env.token)
	if status != 201 {
		t.Fatalf("configured create = %d %s", status, raw)
	}
	if created := assertSummaryBoundary(t, raw); created["modelAlias"] != "k3.2-flash" || created["effort"] != "low" {
		t.Fatalf("configured tier summary = %v", created)
	}
	status, raw = env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "override-wins", "projectId": "demo", "profileId": "good",
		"title": "Override wins", "brief": "hello", "model": "k3.1-pro", "effort": "max",
	}, env.token)
	if status != 201 {
		t.Fatalf("override create = %d %s", status, raw)
	}
	created := assertSummaryBoundary(t, raw)
	if created["modelAlias"] != "k3.1-pro" || created["modelName"] != "Kimi K3.1 Pro" || created["effort"] != "max" {
		t.Fatalf("override summary = %v", created)
	}
}
