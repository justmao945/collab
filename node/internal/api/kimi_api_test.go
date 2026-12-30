package api

import (
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/config"
)

func TestKimiK32FlashAgentCreateAndPrecheck(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "kimi-create-1", "projectId": "demo", "profileId": "task-kimi", "brief": "kimi brief",
	}, env.token)
	if status != 201 {
		t.Fatalf("task-kimi create = %d %s", status, raw)
	}
	summary := assertSummaryBoundary(t, raw)
	if summary["profileId"] != "task-kimi" || summary["profileName"] != "General Worker (Kimi K3.2 Flash)" ||
		summary["modelAlias"] != "k3.2-flash" || summary["modelName"] != "Kimi K3.2 Flash" ||
		summary["effort"] != "high" || summary["profileRevision"] != float64(1) {
		t.Fatalf("task-kimi summary = %v", summary)
	}
	rec, err := env.st.GetWorker(summary["id"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if rec.Provider != "kimi-code" || rec.ModelID != "k3.2-flash" || rec.Executor != "" ||
		rec.Effort != "high" || rec.ContextWindow != 1048576 {
		t.Fatalf("task-kimi record = %+v", rec)
	}
	done := env.waitWorker(rec.ID, "idle")
	if usage, ok := done["usage"].(map[string]any); !ok || usage["contextWindow"] != float64(1048576) {
		t.Fatalf("task-kimi usage = %v", done["usage"])
	}

	noKeys := newAPIEnvWithKeys(t, map[string]string{"opencode-go": "fake", "kimi-code": ""})
	status, raw = noKeys.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "kimi-create-2", "projectId": "demo", "profileId": "task-kimi", "brief": "kimi brief",
	}, noKeys.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("task-kimi missing kimi key = %d %s", status, raw)
	}
	// The hidden k3.1-pro internal spec remains lookupable without adding an agent.
	if _, ok := config.LookupAgent("task-k3.1"); ok {
		t.Fatal("task-k3.1 agent should not exist")
	}
}
