package api

import (
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/config"
)

func TestTierWorkerCreateFreezesResolvedTier(t *testing.T) {
	env := newAPIEnv(t)
	defs := config.ResolveAgents(nil, nil)
	cases := []struct {
		tier, name, provider, modelAlias, modelName, modelID, effort string
		contextWindow                                                int
	}{
		{"small", "Small Worker", "opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "deepseek-v4.1-flash", "low", 1_000_000},
		{"good", "Good Worker", "opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "deepseek-v4.1-flash", "high", 1_000_000},
		{"slow", "Slow Worker", "kimi-code", "k3.1-pro", "Kimi K3.1 Pro", "k3.1-pro", "max", 1_048_576},
	}
	for _, tc := range cases {
		t.Run(tc.tier, func(t *testing.T) {
			status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
				"requestId": "tier-" + tc.tier, "projectId": "demo", "profileId": tc.tier, "title": "Tier task", "brief": "tier brief",
			}, env.token)
			if status != 201 {
				t.Fatalf("create %s = %d %s", tc.tier, status, raw)
			}
			summary := assertSummaryBoundary(t, raw)
			if summary["profileId"] != tc.tier || summary["profileName"] != tc.name ||
				summary["profileRevision"] != float64(2) || summary["modelAlias"] != tc.modelAlias ||
				summary["modelName"] != tc.modelName || summary["effort"] != tc.effort {
				t.Fatalf("summary = %v", summary)
			}
			rec, err := env.st.GetWorker(summary["id"].(string))
			if err != nil {
				t.Fatal(err)
			}
			def, _ := config.FindAgent(defs, tc.tier)
			if rec.Provider != tc.provider || rec.ModelID != tc.modelID || rec.Executor != "" ||
				rec.Effort != tc.effort || rec.ContextWindow != tc.contextWindow ||
				rec.ContextThresholdPercent != config.DefaultContextCompactionPercent ||
				rec.ModelAlias != tc.modelAlias || rec.ModelName != tc.modelName ||
				rec.ProfileName != tc.name || rec.ProfileRevision != 2 || rec.ProfilePrompt != def.Prompt {
				t.Fatalf("record = %+v", rec)
			}
			done := env.waitWorker(rec.ID, "idle")
			if usage, ok := done["usage"].(map[string]any); !ok || usage["contextWindow"] != float64(tc.contextWindow) {
				t.Fatalf("usage = %v", done["usage"])
			}
		})
	}
}

func TestTierProviderPrecheckAndConfiguredFlags(t *testing.T) {
	onlyOpenCode := map[string]string{"opencode-go": "fake", "kimi-code": ""}
	env := newAPIEnvWithKeys(t, onlyOpenCode)
	for _, tier := range []string{"small", "good"} {
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "ok-" + tier, "projectId": "demo", "profileId": tier, "title": "OK task", "brief": "ok brief",
		}, env.token)
		if status != 201 {
			t.Fatalf("create %s = %d %s", tier, status, raw)
		}
	}
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "missing-slow-key", "projectId": "demo", "profileId": "slow", "title": "Slow task", "brief": "slow brief",
	}, env.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("slow missing kimi key = %d %s", status, raw)
	}

	status, raw = env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	ar := decodeBody[struct {
		Agents []map[string]any `json:"agents"`
	}](t, raw)
	for _, a := range ar.Agents {
		want := a["executor"] == "omp" || a["provider"] == "opencode-go"
		if a["configured"] != want {
			t.Fatalf("agent %v configured=%v want %v", a["id"], a["configured"], want)
		}
	}
}

func TestAgentCatalogReflectsAgentsConfig(t *testing.T) {
	agents := &config.AgentsConfig{
		Builtin: &config.BuiltinAgentsConfig{
			Small: config.BuiltinTierConfig{Model: "k3.2-flash", Effort: "max"},
			Slow:  config.BuiltinTierConfig{Model: "deepseek-v4.1-flash", Effort: "low"},
		},
		Omp: &config.OmpAgentsConfig{
			Good: config.OmpTierConfig{Model: "tier-model", Thinking: "high"},
			Slow: config.OmpTierConfig{Thinking: "max"},
		},
	}
	env := newAPIEnvWithOmpAndAgents(t, nil, &config.OmpConfig{
		Path: writeDummyOmp(t), Model: "legacy-model", Thinking: "low",
	}, agents)
	status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	ar := decodeBody[struct {
		Agents []map[string]any `json:"agents"`
	}](t, raw)
	byID := map[string]map[string]any{}
	for _, a := range ar.Agents {
		byID[a["id"].(string)] = a
	}
	if a := byID["small"]; a["provider"] != "kimi-code" || a["modelAlias"] != "k3.2-flash" ||
		a["modelName"] != "Kimi K3.2 Flash" || a["modelId"] != "k3.2-flash" || a["effort"] != "max" {
		t.Fatalf("small override = %v", a)
	}
	if a := byID["slow"]; a["provider"] != "opencode-go" || a["modelAlias"] != "deepseek-v4.1-flash" ||
		a["modelName"] != "DeepSeek V4.1 Flash" || a["modelId"] != "deepseek-v4.1-flash" || a["effort"] != "low" {
		t.Fatalf("slow override = %v", a)
	}
	if a := byID["omp-small"]; a["modelName"] != "legacy-model" || a["modelId"] != "legacy-model" || a["effort"] != "low" {
		t.Fatalf("omp small legacy fallback = %v", a)
	}
	if a := byID["omp-good"]; a["modelName"] != "tier-model" || a["modelId"] != "tier-model" || a["effort"] != "high" {
		t.Fatalf("omp good override = %v", a)
	}
	if a := byID["omp-slow"]; a["modelName"] != "legacy-model" || a["modelId"] != "legacy-model" || a["effort"] != "max" {
		t.Fatalf("omp slow thinking override/legacy model = %v", a)
	}
	status, raw = env.do(http.MethodGet, "/v1/agents/omp-good", nil, env.token)
	if status != 200 {
		t.Fatalf("omp-good detail status=%d body=%s", status, raw)
	}
	detail := decodeBody[map[string]any](t, raw)
	if detail["modelName"] != "tier-model" || detail["modelId"] != "tier-model" || detail["effort"] != "high" ||
		detail["role"] != "task" || detail["revision"] != float64(2) {
		t.Fatalf("omp-good detail = %v", detail)
	}
	for _, path := range []string{"/v1/agents/task", "/v1/agents/task-kimi", "/v1/agents/omp"} {
		status, raw := env.do(http.MethodGet, path, nil, env.token)
		if status != 404 || !strings.Contains(string(raw), "agent_not_found") {
			t.Fatalf("GET %s = %d %s", path, status, raw)
		}
	}
}

func TestAgentThresholdConfigAndFrozenWorker(t *testing.T) {
	thirtyFive := 35
	agents := &config.AgentsConfig{
		Builtin: &config.BuiltinAgentsConfig{
			Small: config.BuiltinTierConfig{ContextThresholdPercent: &thirtyFive},
		},
	}
	env := newAPIEnvWithAgents(t, nil, agents)
	status, raw := env.do(http.MethodGet, "/v1/agents/small", nil, env.token)
	if status != 200 {
		t.Fatalf("small detail status=%d body=%s", status, raw)
	}
	small := decodeBody[map[string]any](t, raw)
	if small["contextThresholdPercent"] != float64(35) {
		t.Fatalf("small threshold = %v, want 35", small["contextThresholdPercent"])
	}
	status, raw = env.do(http.MethodGet, "/v1/agents/good", nil, env.token)
	if status != 200 {
		t.Fatalf("good detail status=%d body=%s", status, raw)
	}
	good := decodeBody[map[string]any](t, raw)
	if good["contextThresholdPercent"] != float64(config.DefaultContextCompactionPercent) {
		t.Fatalf("good threshold = %v, want default 50", good["contextThresholdPercent"])
	}
	status, raw = env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 || strings.Contains(string(raw), "contextThresholdPercent") {
		t.Fatalf("agent list exposed threshold or failed: %d %s", status, raw)
	}
	status, raw = env.do(http.MethodGet, "/v1/agents/omp-good", nil, env.token)
	if status != 200 || strings.Contains(string(raw), "contextThresholdPercent") {
		t.Fatalf("omp detail exposed threshold or failed: %d %s", status, raw)
	}

	status, raw = env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "thr-small", "projectId": "demo", "profileId": "small", "title": "Threshold task", "brief": "brief",
	}, env.token)
	if status != 201 {
		t.Fatalf("create small = %d %s", status, raw)
	}
	id := decodeBody[map[string]any](t, raw)["id"].(string)
	if strings.Contains(string(raw), "contextThresholdPercent") {
		t.Fatalf("created summary exposed threshold: %s", raw)
	}
	rec, err := env.st.GetWorker(id)
	if err != nil {
		t.Fatal(err)
	}
	if rec.ContextThresholdPercent != 35 {
		t.Fatalf("frozen threshold = %d, want 35", rec.ContextThresholdPercent)
	}
	env.waitWorker(id, "idle")
}
