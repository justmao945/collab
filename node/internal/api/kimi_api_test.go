package api

import (
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/config"
)

func TestKimiTierOverrideCreateAndPrecheck(t *testing.T) {
	agents := &config.AgentsConfig{
		Builtin: &config.BuiltinAgentsConfig{
			Good: config.BuiltinTierConfig{Model: "k3.2-flash", Effort: "max"},
		},
	}
	env := newAPIEnvWithAgents(t, nil, agents)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "kimi-create-1", "projectId": "demo", "profileId": "good", "title": "Kimi task", "brief": "kimi brief",
	}, env.token)
	if status != 201 {
		t.Fatalf("kimi good create = %d %s", status, raw)
	}
	summary := assertSummaryBoundary(t, raw)
	if summary["profileId"] != "good" || summary["profileName"] != "Good Worker" ||
		summary["modelAlias"] != "k3.2-flash" || summary["modelName"] != "Kimi K3.2 Flash" ||
		summary["effort"] != "max" || summary["profileRevision"] != float64(2) {
		t.Fatalf("kimi good summary = %v", summary)
	}
	rec, err := env.st.GetWorker(summary["id"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if rec.Provider != "kimi-code" || rec.ModelID != "k3.2-flash" || rec.Executor != "" ||
		rec.Effort != "max" || rec.ContextWindow != 1048576 {
		t.Fatalf("kimi good record = %+v", rec)
	}
	done := env.waitWorker(rec.ID, "idle")
	if usage, ok := done["usage"].(map[string]any); !ok || usage["contextWindow"] != float64(1048576) {
		t.Fatalf("kimi good usage = %v", done["usage"])
	}

	// A native tier pointed at a kimi-code model prechecks the configured provider key.
	noKeys := newAPIEnvWithAgents(t, map[string]string{"opencode-go": "fake", "kimi-code": ""}, agents)
	status, raw = noKeys.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "kimi-create-2", "projectId": "demo", "profileId": "good", "title": "Kimi task 2", "brief": "kimi brief",
	}, noKeys.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("kimi good missing kimi key = %d %s", status, raw)
	}
	// The hidden k3.1-pro/k3.2-flash catalog entries do not add legacy agent ids.
	resolved := config.ResolveAgents(agents, nil)
	for _, removed := range []string{"task-k3.1", "task-kimi"} {
		if _, ok := config.FindAgent(resolved, removed); ok {
			t.Fatalf("%s agent should not exist", removed)
		}
	}
}
