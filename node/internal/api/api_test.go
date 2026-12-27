package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/store"
)

func TestHealthPairCatalogsNodeAndRemovedRoutes(t *testing.T) {
	env := newAPIEnv(t)
	if status, raw := env.do(http.MethodGet, "/healthz", nil, ""); status != 200 || !strings.Contains(string(raw), `"status":"ok"`) {
		t.Fatalf("healthz = %d %s", status, raw)
	}
	if status, _ := env.do(http.MethodPost, "/healthz", nil, ""); status != 405 {
		t.Fatalf("POST healthz status = %d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/node", nil, ""); status != 401 {
		t.Fatalf("unauth node status = %d", status)
	}
	// Wrong nodeId must not consume the valid pairing code.
	pairing, err := store.GeneratePairing(env.dataDir)
	if err != nil {
		t.Fatal(err)
	}
	status, raw := env.do(http.MethodPost, "/v1/pair", map[string]any{
		"nodeId": "wrong-node", "code": pairing.Code, "deviceName": "phone",
	}, "")
	if status != 401 || !strings.Contains(string(raw), "invalid_pairing_code") {
		t.Fatalf("wrong nodeId pair = %d %s", status, raw)
	}
	status, raw = env.do(http.MethodPost, "/v1/pair", map[string]any{
		"nodeId": env.cfg.NodeID, "code": pairing.Code, "deviceName": "phone",
	}, "")
	if status != 200 {
		t.Fatalf("correct pair after wrong nodeId = %d %s", status, raw)
	}
	status, _ = env.do(http.MethodPost, "/v1/pair", map[string]any{
		"nodeId": env.cfg.NodeID, "code": pairing.Code, "deviceName": "phone2",
	}, "")
	if status != 401 {
		t.Fatalf("reuse pairing status = %d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/pair", nil, ""); status != 405 {
		t.Fatalf("GET pair status = %d", status)
	}

	status, raw = env.do(http.MethodGet, "/v1/node", nil, env.token)
	if status != 200 {
		t.Fatalf("node status=%d body=%s", status, raw)
	}
	node := decodeBody[map[string]any](t, raw)
	if len(node) != 4 || node["nodeId"] != env.cfg.NodeID || node["nodeName"] != env.cfg.NodeName || node["version"] != Version || node["startedAt"] == "" {
		t.Fatalf("node payload = %v", node)
	}
	for _, forbidden := range []string{"epoch", "headSeq", "publicOrigin", "limits", "listen", "dataDir"} {
		if _, ok := node[forbidden]; ok {
			t.Fatalf("node payload contains %q: %v", forbidden, node)
		}
	}
	if status, _ := env.do(http.MethodPut, "/v1/node", map[string]any{}, env.token); status != 405 {
		t.Fatalf("PUT node status = %d", status)
	}

	status, raw = env.do(http.MethodGet, "/v1/projects", nil, env.token)
	if status != 200 {
		t.Fatalf("projects status=%d body=%s", status, raw)
	}
	pr := decodeBody[struct {
		Projects []map[string]any `json:"projects"`
	}](t, raw)
	if len(pr.Projects) != 1 || len(pr.Projects[0]) != 4 {
		t.Fatalf("projects = %v", pr.Projects)
	}
	p := pr.Projects[0]
	if p["id"] != "demo" || p["name"] != "project" || p["root"] != env.project || p["activeWorkers"].(float64) != 0 {
		t.Fatalf("project detail = %v", p)
	}

	status, raw = env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 || strings.Contains(string(raw), "prompt") {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	ar := decodeBody[struct {
		Agents []map[string]any `json:"agents"`
	}](t, raw)
	if len(ar.Agents) != 2 {
		t.Fatalf("agents = %v", ar.Agents)
	}
	byID := map[string]map[string]any{}
	for _, a := range ar.Agents {
		byID[a["id"].(string)] = a
		if len(a) != 9 {
			t.Fatalf("agent fields leaked/unexpected: %v", a)
		}
	}
	task := byID["task"]
	if task["description"] != "General coding, debugging, refactoring, tests, and docs" ||
		task["provider"] != "opencode-go" || task["modelAlias"] != "deepseek-v4.1-flash" ||
		task["modelName"] != "DeepSeek V4.1 Flash" || task["modelId"] != "deepseek-v4.1-flash" ||
		task["effort"] != "max" || task["revision"] != float64(1) {
		t.Fatalf("task agent = %v", task)
	}
	designer := byID["designer"]
	if designer["description"] != "UI/UX, visual and interaction design and implementation" ||
		designer["provider"] != "kimi-code" || designer["modelAlias"] != "k3.1-pro" ||
		designer["modelName"] != "Kimi K3.1 Pro" || designer["modelId"] != "k3.1-pro" ||
		designer["effort"] != "max" || designer["revision"] != float64(1) {
		t.Fatalf("designer agent = %v", designer)
	}

	status, raw = env.do(http.MethodGet, "/v1/providers", nil, env.token)
	if status != 200 {
		t.Fatalf("providers status=%d body=%s", status, raw)
	}
	if strings.Contains(string(raw), "fake-opencode-secret-key") || strings.Contains(string(raw), "fake-kimi-secret-key") {
		t.Fatalf("providers leaked key: %s", raw)
	}
	providers := decodeBody[struct {
		Providers []map[string]any `json:"providers"`
	}](t, raw)
	if len(providers.Providers) != 2 {
		t.Fatalf("providers = %v", providers.Providers)
	}
	for _, p := range providers.Providers {
		if len(p) != 3 || p["configured"] != true {
			t.Fatalf("provider fields = %v", p)
		}
	}

	removed := []struct {
		method string
		path   string
	}{
		{"GET", "/v1/models"}, {"POST", "/v1/models"}, {"GET", "/v1/profiles"}, {"POST", "/v1/profiles"},
		{"GET", "/v1/devices"}, {"POST", "/v1/devices/d1/revoke"}, {"GET", "/v1/logs"}, {"GET", "/v1/events"},
		{"GET", "/v1/ws"}, {"PUT", "/v1/providers/opencode-go/key"}, {"DELETE", "/v1/providers/opencode-go/key"},
		{"POST", "/v1/projects"}, {"GET", "/v1/projects/demo"}, {"PUT", "/v1/projects/demo"}, {"DELETE", "/v1/projects/demo"},
		{"GET", "/v1/tasks"}, {"GET", "/v1/workers/id/disconnect"},
	}
	for _, rt := range removed {
		if status, raw := env.do(rt.method, rt.path, map[string]any{}, env.token); status != 404 && status != 405 {
			t.Fatalf("%s %s status=%d body=%s, want 404 or 405", rt.method, rt.path, status, raw)
		}
	}
	// Deliberate non-JSON trailing check for hidden old route aliases.
	if status, _ := env.do(http.MethodGet, "/config/api/overview", nil, env.token); status != 404 {
		t.Fatalf("legacy console route status = %d", status)
	}

	// Devices file must be bound to nodeId and store only a hash.
	rawConfig, _ := json.Marshal(env.st.Config())
	if strings.Contains(string(rawConfig), "deviceToken") {
		t.Fatalf("config marshaled device token unexpectedly: %s", rawConfig)
	}
}
