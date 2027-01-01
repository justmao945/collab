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
	if len(ar.Agents) != 6 {
		t.Fatalf("agents = %v", ar.Agents)
	}
	listKeys := map[string]bool{
		"id": true, "name": true, "description": true, "tier": true, "executor": true,
		"provider": true, "modelAlias": true, "modelName": true, "modelId": true,
		"effort": true, "role": true, "revision": true, "configured": true,
	}
	wantAgents := []struct {
		id, name, desc, tier, exec, provider, alias, modelName, modelID, effort, role string
	}{
		{"small", "Small Worker", "Trivial mechanical single-step tasks: renames, boilerplate, and quick lookups", "small", "builtin", "opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "deepseek-v4.1-flash", "low", ""},
		{"omp-small", "omp Small", "Trivial mechanical single-step tasks: renames, boilerplate, and quick lookups; run by omp with the desktop omp configuration, tools, skills, and MCP", "small", "omp", "omp", "omp", "omp default", "", "", "smol"},
		{"good", "Good Worker", "Default for most tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs", "good", "builtin", "opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "deepseek-v4.1-flash", "high", ""},
		{"omp-good", "omp Good", "Default for most tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs; run by omp with the desktop omp configuration, tools, skills, and MCP", "good", "omp", "omp", "omp", "omp default", "", "", "task"},
		{"slow", "Slow Worker", "Advisor/reviewer and designer: complex analysis, system and UI design, architecture and plan/diff review", "slow", "builtin", "kimi-code", "k3.1-pro", "Kimi K3.1 Pro", "k3.1-pro", "max", ""},
		{"omp-slow", "omp Slow", "Advisor/reviewer and designer: complex analysis, system and UI design, architecture and plan/diff review; run by omp with the desktop omp configuration, tools, skills, and MCP", "slow", "omp", "omp", "omp", "omp default", "", "", "slow"},
	}
	for i, a := range ar.Agents {
		if len(a) != len(listKeys) {
			t.Fatalf("agent list fields = %v", a)
		}
		for k := range listKeys {
			if _, ok := a[k]; !ok {
				t.Fatalf("agent list missing %q: %v", k, a)
			}
		}
		for _, forbidden := range []string{"prompt", "tools", "contextWindow", "contextThresholdPercent"} {
			if _, ok := a[forbidden]; ok {
				t.Fatalf("agent list exposed %s: %v", forbidden, a)
			}
		}
		want := wantAgents[i]
		if a["id"] != want.id || a["name"] != want.name || a["description"] != want.desc ||
			a["tier"] != want.tier || a["executor"] != want.exec || a["provider"] != want.provider ||
			a["modelAlias"] != want.alias || a["modelName"] != want.modelName || a["modelId"] != want.modelID ||
			a["effort"] != want.effort || a["role"] != want.role || a["revision"] != float64(2) ||
			a["configured"] != true {
			t.Fatalf("agent[%d] = %v, want %+v", i, a, want)
		}
	}

	resolved := config.ResolveAgents(nil, nil)
	smallDef, _ := config.FindAgent(resolved, "small")
	goodDef, _ := config.FindAgent(resolved, "good")
	slowDef, _ := config.FindAgent(resolved, "slow")
	ompGoodDef, _ := config.FindAgent(resolved, "omp-good")

	status, raw = env.do(http.MethodGet, "/v1/agents/small", nil, env.token)
	if status != 200 {
		t.Fatalf("agent detail status=%d body=%s", status, raw)
	}
	detail := decodeBody[map[string]any](t, raw)
	if config.DefaultContextCompactionPercent != 50 {
		t.Fatalf("DefaultContextCompactionPercent = %d, want 50", config.DefaultContextCompactionPercent)
	}
	detailKeys := map[string]bool{}
	for k := range listKeys {
		detailKeys[k] = true
	}
	for _, k := range []string{"contextWindow", "contextThresholdPercent", "prompt", "tools"} {
		detailKeys[k] = true
	}
	if len(detail) != len(detailKeys) {
		t.Fatalf("agent detail fields = %v", detail)
	}
	for k := range detailKeys {
		if _, ok := detail[k]; !ok {
			t.Fatalf("agent detail missing %q: %v", k, detail)
		}
	}
	if detail["id"] != "small" || detail["name"] != "Small Worker" ||
		detail["description"] != smallDef.IntendedUse || detail["tier"] != "small" || detail["executor"] != "builtin" ||
		detail["provider"] != "opencode-go" || detail["modelAlias"] != "deepseek-v4.1-flash" ||
		detail["modelName"] != "DeepSeek V4.1 Flash" || detail["modelId"] != "deepseek-v4.1-flash" ||
		detail["effort"] != "low" || detail["role"] != "" || detail["revision"] != float64(2) ||
		detail["configured"] != true ||
		detail["contextWindow"] != float64(1000000) ||
		detail["contextThresholdPercent"] != float64(config.DefaultContextCompactionPercent) ||
		detail["prompt"] != smallDef.Prompt {
		t.Fatalf("small agent detail = %v", detail)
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

	status, raw = env.do(http.MethodGet, "/v1/agents/slow", nil, env.token)
	if status != 200 {
		t.Fatalf("slow detail status=%d body=%s", status, raw)
	}
	slowDetail := decodeBody[map[string]any](t, raw)
	if slowDetail["id"] != "slow" || slowDetail["name"] != "Slow Worker" ||
		slowDetail["description"] != slowDef.IntendedUse || slowDetail["provider"] != "kimi-code" ||
		slowDetail["modelAlias"] != "k3.1-pro" || slowDetail["modelName"] != "Kimi K3.1 Pro" ||
		slowDetail["modelId"] != "k3.1-pro" || slowDetail["effort"] != "max" ||
		slowDetail["revision"] != float64(2) || slowDetail["prompt"] != slowDef.Prompt ||
		slowDetail["contextWindow"] != float64(1048576) ||
		slowDetail["contextThresholdPercent"] != float64(config.DefaultContextCompactionPercent) {
		t.Fatalf("slow detail = %v", slowDetail)
	}
	slowTools, ok := slowDetail["tools"].([]any)
	if !ok || len(slowTools) != len(defs) {
		t.Fatalf("slow tools = %v", slowDetail["tools"])
	}

	status, raw = env.do(http.MethodGet, "/v1/agents/omp-good", nil, env.token)
	if status != 200 {
		t.Fatalf("omp detail status=%d body=%s", status, raw)
	}
	ompDetail := decodeBody[map[string]any](t, raw)
	ompDetailKeys := map[string]bool{}
	for k := range listKeys {
		ompDetailKeys[k] = true
	}
	ompDetailKeys["prompt"] = true
	ompDetailKeys["tools"] = true
	if len(ompDetail) != len(ompDetailKeys) {
		t.Fatalf("omp detail fields = %v", ompDetail)
	}
	for k := range ompDetailKeys {
		if _, ok := ompDetail[k]; !ok {
			t.Fatalf("omp detail missing %q: %v", k, ompDetail)
		}
	}
	for _, key := range []string{"contextWindow", "contextThresholdPercent"} {
		if _, ok := ompDetail[key]; ok {
			t.Fatalf("omp detail exposed %q: %v", key, ompDetail)
		}
	}
	if ompDetail["id"] != "omp-good" || ompDetail["name"] != "omp Good" ||
		ompDetail["description"] != ompGoodDef.IntendedUse || ompDetail["tier"] != "good" ||
		ompDetail["executor"] != "omp" || ompDetail["provider"] != "omp" ||
		ompDetail["modelAlias"] != "omp" || ompDetail["modelName"] != "omp default" ||
		ompDetail["modelId"] != "" || ompDetail["effort"] != "" || ompDetail["role"] != "task" ||
		ompDetail["revision"] != float64(2) || ompDetail["configured"] != true ||
		ompDetail["prompt"] != goodDef.Prompt {
		t.Fatalf("omp detail = %v", ompDetail)
	}
	ompTools, ok := ompDetail["tools"].([]any)
	if !ok || len(ompTools) != 0 {
		t.Fatalf("omp detail tools = %v", ompDetail["tools"])
	}

	for _, path := range []string{"/v1/agents/omp", "/v1/agents/task", "/v1/agents/task-kimi", "/v1/agents/designer", "/v1/agents/missing", "/v1/agents/", "/v1/agents/small/extra", "/v1/agents/omp-good/extra"} {
		if status, raw := env.do(http.MethodGet, path, nil, env.token); status != 404 {
			t.Fatalf("GET %s status=%d body=%s", path, status, raw)
		}
	}
	for _, agentID := range []string{"small", "omp-small", "good", "slow", "omp-slow"} {
		for _, method := range []string{http.MethodPost, http.MethodPut, http.MethodDelete} {
			if status, raw := env.do(method, "/v1/agents/"+agentID, map[string]any{}, env.token); status != 405 {
				t.Fatalf("%s /v1/agents/%s status=%d body=%s", method, agentID, status, raw)
			}
		}
	}
	for _, removed := range []string{"task", "task-kimi", "omp"} {
		for _, method := range []string{http.MethodPost, http.MethodPut, http.MethodDelete} {
			if status, raw := env.do(method, "/v1/agents/"+removed, map[string]any{}, env.token); status != 405 {
				t.Fatalf("%s /v1/agents/%s status=%d body=%s", method, removed, status, raw)
			}
		}
	}
	if status, _ := env.do(http.MethodGet, "/v1/agents/small", nil, ""); status != 401 {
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
	if len(providers.Providers) != 3 {
		t.Fatalf("providers = %v", providers.Providers)
	}
	wantIDs := []string{"kimi-code", "opencode-go", "omp"}
	for i, p := range providers.Providers {
		if len(p) != 3 || p["configured"] != true || p["id"] != wantIDs[i] {
			t.Fatalf("provider %d fields = %v", i, p)
		}
	}
	if providers.Providers[2]["name"] != "omp" {
		t.Fatalf("omp provider name = %v", providers.Providers[2])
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
