package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"collab/node/internal/config"
	"collab/node/internal/store"
	"collab/node/internal/tools"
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
	if len(ar.Agents) != 1 {
		t.Fatalf("agents = %v", ar.Agents)
	}
	for _, a := range ar.Agents {
		if a["id"] != "task" || len(a) != 9 {
			t.Fatalf("agent list fields = %v", a)
		}
		if _, ok := a["contextThresholdPercent"]; ok {
			t.Fatalf("agent list exposed threshold: %v", a)
		}
	}
	task := ar.Agents[0]
	if task["description"] != "General coding, debugging, refactoring, tests, and docs" ||
		task["provider"] != "opencode-go" || task["modelAlias"] != "deepseek-v4.1-flash" ||
		task["modelName"] != "DeepSeek V4.1 Flash" || task["modelId"] != "deepseek-v4.1-flash" ||
		task["effort"] != "max" || task["revision"] != float64(1) {
		t.Fatalf("task agent = %v", task)
	}
	if _, ok := task["prompt"]; ok {
		t.Fatalf("agent list exposed prompt: %v", task)
	}

	status, raw = env.do(http.MethodGet, "/v1/agents/task", nil, env.token)
	if status != 200 {
		t.Fatalf("agent detail status=%d body=%s", status, raw)
	}
	detail := decodeBody[map[string]any](t, raw)
	if config.ContextCompactionPercent != 50 {
		t.Fatalf("ContextCompactionPercent = %d, want 50", config.ContextCompactionPercent)
	}
	detailKeys := map[string]bool{
		"id": true, "name": true, "description": true, "provider": true,
		"modelAlias": true, "modelName": true, "modelId": true, "effort": true,
		"revision": true, "contextWindow": true, "contextThresholdPercent": true,
		"prompt": true, "tools": true,
	}
	if len(detail) != len(detailKeys) {
		t.Fatalf("agent detail fields = %v", detail)
	}
	for k := range detailKeys {
		if _, ok := detail[k]; !ok {
			t.Fatalf("agent detail missing %q: %v", k, detail)
		}
	}
	if detail["id"] != "task" || detail["name"] != "General Worker" ||
		detail["description"] != "General coding, debugging, refactoring, tests, and docs" ||
		detail["provider"] != "opencode-go" || detail["modelAlias"] != "deepseek-v4.1-flash" ||
		detail["modelName"] != "DeepSeek V4.1 Flash" || detail["modelId"] != "deepseek-v4.1-flash" ||
		detail["effort"] != "max" || detail["revision"] != float64(1) ||
		detail["contextWindow"] != float64(1000000) ||
		detail["contextThresholdPercent"] != float64(config.ContextCompactionPercent) ||
		detail["prompt"] != "You are a general-purpose coding worker. Follow the user's requested scope exactly. Inspect the relevant files and current project state before editing. Implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes and report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data." {
		t.Fatalf("agent detail = %v", detail)
	}
	if strings.Contains(string(raw), "fake-opencode-secret-key") || strings.Contains(string(raw), "fake-kimi-secret-key") {
		t.Fatalf("agent detail leaked provider key: %s", raw)
	}
	defs := tools.Definitions()
	toolList, ok := detail["tools"].([]any)
	if !ok || len(toolList) != len(defs) {
		t.Fatalf("agent tools = %v", detail["tools"])
	}
	for i, def := range defs {
		tool, ok := toolList[i].(map[string]any)
		if !ok || len(tool) != 2 || tool["name"] != def.Function.Name || tool["description"] != def.Function.Description {
			t.Fatalf("agent tool %d = %v, want %s", i, toolList[i], def.Function.Name)
		}
	}
	for _, path := range []string{"/v1/agents/designer", "/v1/agents/missing", "/v1/agents/", "/v1/agents/task/extra"} {
		if status, raw := env.do(http.MethodGet, path, nil, env.token); status != 404 {
			t.Fatalf("GET %s status=%d body=%s", path, status, raw)
		}
	}
	for _, method := range []string{http.MethodPost, http.MethodPut, http.MethodDelete} {
		if status, raw := env.do(method, "/v1/agents/task", map[string]any{}, env.token); status != 405 {
			t.Fatalf("%s /v1/agents/task status=%d body=%s", method, status, raw)
		}
	}
	if status, _ := env.do(http.MethodGet, "/v1/agents/task", nil, ""); status != 401 {
		t.Fatalf("unauthenticated agent detail status = %d", status)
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
