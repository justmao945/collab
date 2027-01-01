package api

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/agent"
	"collab/node/internal/config"
)

type fakeOmpRoleResolver struct {
	mu        sync.Mutex
	models    map[string]agent.OmpModelInfo
	err       error
	block     bool
	calls     int
	selectors [][]string
}

func (f *fakeOmpRoleResolver) ResolveModels(ctx context.Context, selectors []string) (map[string]agent.OmpModelInfo, error) {
	f.mu.Lock()
	f.calls++
	f.selectors = append(f.selectors, append([]string(nil), selectors...))
	models, err, block := f.models, f.err, f.block
	f.mu.Unlock()
	if block {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	if err != nil {
		return nil, err
	}
	out := make(map[string]agent.OmpModelInfo, len(selectors))
	for _, selector := range selectors {
		if info, ok := models[selector]; ok {
			out[selector] = info
		}
	}
	return out, nil
}

func (f *fakeOmpRoleResolver) snapshot() (int, [][]string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.calls, append([][]string(nil), f.selectors...)
}

func (f *fakeOmpRoleResolver) setModels(models map[string]agent.OmpModelInfo) {
	f.mu.Lock()
	f.models = models
	f.mu.Unlock()
}

func installedRoleModels() map[string]agent.OmpModelInfo {
	return map[string]agent.OmpModelInfo{
		"@smol": {Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash 1214", Effort: "low", ContextWindow: 1_000_000},
		"@task": {Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash 1214", Effort: "high", ContextWindow: 1_000_000},
		"@slow": {Provider: "kimi-code", ModelID: "k3.1-pro", ModelName: "K3.1 Pro", Effort: "max", ContextWindow: 1_048_576},
	}
}

func TestOmpAgentsReportResolvedRoleDefaults(t *testing.T) {
	env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)})
	fake := &fakeOmpRoleResolver{models: installedRoleModels()}
	env.node.ompRoles = newOmpRoleCache(fake, time.Minute, time.Second)

	status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	list := decodeBody[struct {
		Agents []map[string]any `json:"agents"`
	}](t, raw)
	if len(list.Agents) != 6 {
		t.Fatalf("agents = %v", list.Agents)
	}
	byID := map[string]map[string]any{}
	for _, a := range list.Agents {
		if len(a) != 13 {
			t.Fatalf("agent list keys changed: %v", a)
		}
		byID[a["id"].(string)] = a
	}
	want := map[string]struct {
		provider, modelID, modelName, effort string
		contextWindow                        int
	}{
		"omp-small": {"opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash 1214", "low", 1_000_000},
		"omp-good":  {"opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash 1214", "high", 1_000_000},
		"omp-slow":  {"kimi-code", "k3.1-pro", "K3.1 Pro", "max", 1_048_576},
	}
	for id, w := range want {
		a := byID[id]
		if a["provider"] != w.provider || a["modelId"] != w.modelID || a["modelName"] != w.modelName ||
			a["effort"] != w.effort || a["modelAlias"] != "omp" {
			t.Fatalf("%s list = %v, want %+v", id, a, w)
		}
	}
	if a := byID["small"]; a["provider"] != "opencode-go" || a["modelName"] != "DeepSeek V4.1 Flash" || a["effort"] != "low" {
		t.Fatalf("builtin small changed: %v", a)
	}

	for id, w := range want {
		status, raw := env.do(http.MethodGet, "/v1/agents/"+id, nil, env.token)
		if status != 200 {
			t.Fatalf("detail %s status=%d body=%s", id, status, raw)
		}
		detail := decodeBody[map[string]any](t, raw)
		if detail["provider"] != w.provider || detail["modelId"] != w.modelID ||
			detail["modelName"] != w.modelName || detail["effort"] != w.effort ||
			detail["modelAlias"] != "omp" {
			t.Fatalf("%s detail = %v, want %+v", id, detail, w)
		}
		if detail["contextWindow"] != float64(w.contextWindow) {
			t.Fatalf("%s detail contextWindow = %v, want %d", id, detail["contextWindow"], w.contextWindow)
		}
		if _, ok := detail["contextThresholdPercent"]; ok {
			t.Fatalf("%s detail unexpectedly has contextThresholdPercent: %v", id, detail)
		}
		if tools, ok := detail["tools"].([]any); !ok || len(tools) != 0 {
			t.Fatalf("%s detail tools = %v", id, detail["tools"])
		}
	}
	if calls, selectors := fake.snapshot(); calls != 1 || len(selectors[0]) != 3 ||
		selectors[0][0] != "@smol" || selectors[0][1] != "@task" || selectors[0][2] != "@slow" {
		t.Fatalf("resolver calls=%d selectors=%v", calls, selectors)
	}
}

func TestOmpAgentFieldPrecedence(t *testing.T) {
	t.Run("explicit tier and legacy global", func(t *testing.T) {
		agents := &config.AgentsConfig{
			Omp: &config.OmpAgentsConfig{
				Small: config.OmpTierConfig{Model: "tier-explicit", Thinking: "xhigh"},
				Good:  config.OmpTierConfig{Thinking: "medium"},
			},
		}
		env := newAPIEnvWithOmpAndAgents(t, nil, &config.OmpConfig{
			Path: writeDummyOmp(t), Model: "legacy-legacy", Thinking: "low",
		}, agents)
		fake := &fakeOmpRoleResolver{models: map[string]agent.OmpModelInfo{
			"tier-explicit": {Provider: "tier-prov", ModelID: "tier-real-id", ModelName: "Tier Display", Effort: "low", ContextWindow: 128_000},
			"legacy-legacy": {Provider: "legacy-prov", ModelID: "legacy-real-id", ModelName: "Legacy Display", Effort: "high", ContextWindow: 64_000},
		}}
		env.node.ompRoles = newOmpRoleCache(fake, time.Minute, time.Second)

		status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
		if status != 200 {
			t.Fatalf("agents status=%d body=%s", status, raw)
		}
		list := decodeBody[struct {
			Agents []map[string]any `json:"agents"`
		}](t, raw)
		byID := map[string]map[string]any{}
		for _, a := range list.Agents {
			byID[a["id"].(string)] = a
		}
		if a := byID["omp-small"]; a["provider"] != "tier-prov" || a["modelId"] != "tier-explicit" ||
			a["modelName"] != "Tier Display" || a["effort"] != "xhigh" {
			t.Fatalf("omp-small = %v", a)
		}
		if a := byID["omp-good"]; a["provider"] != "legacy-prov" || a["modelId"] != "legacy-legacy" ||
			a["modelName"] != "Legacy Display" || a["effort"] != "medium" {
			t.Fatalf("omp-good = %v", a)
		}
		if a := byID["omp-slow"]; a["provider"] != "legacy-prov" || a["modelId"] != "legacy-legacy" ||
			a["modelName"] != "Legacy Display" || a["effort"] != "low" {
			t.Fatalf("omp-slow = %v", a)
		}
		status, raw = env.do(http.MethodGet, "/v1/agents/omp-small", nil, env.token)
		if status != 200 {
			t.Fatalf("detail status=%d body=%s", status, raw)
		}
		detail := decodeBody[map[string]any](t, raw)
		if detail["contextWindow"] != float64(128_000) || detail["provider"] != "tier-prov" {
			t.Fatalf("omp-small detail = %v", detail)
		}
		if calls, selectors := fake.snapshot(); calls != 1 || len(selectors[0]) != 2 ||
			selectors[0][0] != "tier-explicit" || selectors[0][1] != "legacy-legacy" {
			t.Fatalf("dedupe selectors = %v calls=%d", selectors, calls)
		}
	})
	t.Run("unresolved explicit keeps configured value", func(t *testing.T) {
		agents := &config.AgentsConfig{Omp: &config.OmpAgentsConfig{
			Small: config.OmpTierConfig{Model: "unresolved-model", Thinking: "high"},
		}}
		env := newAPIEnvWithOmpAndAgents(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)}, agents)
		env.node.ompRoles = newOmpRoleCache(&fakeOmpRoleResolver{err: errors.New("boom")}, time.Minute, time.Second)
		status, raw := env.do(http.MethodGet, "/v1/agents/omp-small", nil, env.token)
		if status != 200 {
			t.Fatalf("detail status=%d body=%s", status, raw)
		}
		detail := decodeBody[map[string]any](t, raw)
		if detail["provider"] != "omp" || detail["modelId"] != "unresolved-model" ||
			detail["modelName"] != "unresolved-model" || detail["effort"] != "high" {
			t.Fatalf("unresolved explicit detail = %v", detail)
		}
		if _, ok := detail["contextWindow"]; ok {
			t.Fatalf("unresolved explicit exposed contextWindow: %v", detail)
		}
	})
	t.Run("unresolved role falls back to omp default", func(t *testing.T) {
		env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)})
		env.node.ompRoles = newOmpRoleCache(&fakeOmpRoleResolver{err: errors.New("boom")}, time.Minute, time.Second)
		status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
		if status != 200 {
			t.Fatalf("agents status=%d body=%s", status, raw)
		}
		list := decodeBody[struct {
			Agents []map[string]any `json:"agents"`
		}](t, raw)
		for _, a := range list.Agents {
			if a["executor"] != "omp" {
				continue
			}
			if a["provider"] != "omp" || a["modelId"] != "" || a["modelName"] != "omp default" || a["effort"] != "" {
				t.Fatalf("unresolved omp agent = %v", a)
			}
		}
	})
}

func TestOmpRoleCacheTTLCache(t *testing.T) {
	env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)})
	fake := &fakeOmpRoleResolver{models: installedRoleModels()}
	current := time.Date(2026, 1, 2, 3, 4, 5, 0, time.UTC)
	cache := newOmpRoleCache(fake, 60*time.Second, time.Second)
	cache.now = func() time.Time { return current }
	env.node.ompRoles = cache

	for range 2 {
		status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
		if status != 200 {
			t.Fatalf("agents status=%d body=%s", status, raw)
		}
	}
	if calls, _ := fake.snapshot(); calls != 1 {
		t.Fatalf("resolver calls within TTL = %d, want 1", calls)
	}
	current = current.Add(31 * time.Second)
	if status, _ := env.do(http.MethodGet, "/v1/agents", nil, env.token); status != 200 {
		t.Fatalf("agents status=%d", status)
	}
	if calls, _ := fake.snapshot(); calls != 1 {
		t.Fatalf("resolver calls at 31s = %d, want 1", calls)
	}
	current = current.Add(30 * time.Second)
	fake.setModels(map[string]agent.OmpModelInfo{
		"@smol": {Provider: "new-prov", ModelID: "new-id", ModelName: "New Name", Effort: "low", ContextWindow: 11},
		"@task": {Provider: "new-prov", ModelID: "new-id", ModelName: "New Name", Effort: "high", ContextWindow: 11},
		"@slow": {Provider: "new-prov", ModelID: "new-id", ModelName: "New Name", Effort: "max", ContextWindow: 11},
	})
	status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	if calls, _ := fake.snapshot(); calls != 2 {
		t.Fatalf("resolver calls after TTL = %d, want 2", calls)
	}
	if !strings.Contains(string(raw), `"modelName":"New Name"`) {
		t.Fatalf("refreshed agents body = %s", raw)
	}
}

func TestOmpRoleResolutionTimeoutFailsSoft(t *testing.T) {
	env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)})
	env.node.ompRoles = newOmpRoleCache(&fakeOmpRoleResolver{block: true}, time.Minute, 30*time.Millisecond)
	start := time.Now()
	status, raw := env.do(http.MethodGet, "/v1/agents", nil, env.token)
	if status != 200 {
		t.Fatalf("agents status=%d body=%s", status, raw)
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("agents blocked for %v", elapsed)
	}
	list := decodeBody[struct {
		Agents []map[string]any `json:"agents"`
	}](t, raw)
	for _, a := range list.Agents {
		if a["executor"] == "omp" && (a["provider"] != "omp" || a["modelName"] != "omp default" || a["modelId"] != "" || a["effort"] != "") {
			t.Fatalf("timeout fallback agent = %v", a)
		}
	}
}

func TestOmpWorkerCreateFreezesResolvedModel(t *testing.T) {
	t.Run("resolved role model", func(t *testing.T) {
		env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)})
		env.node.ompRoles = newOmpRoleCache(&fakeOmpRoleResolver{models: installedRoleModels()}, time.Minute, time.Second)
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "omp-resolved-create", "projectId": "demo", "profileId": "omp-small", "title": "OMP resolved", "brief": "resolved brief",
		}, env.token)
		if status != 201 {
			t.Fatalf("create status=%d body=%s", status, raw)
		}
		summary := assertSummaryBoundary(t, raw)
		if summary["modelAlias"] != "omp" || summary["modelName"] != "DeepSeek V4.1 Flash 1214" || summary["effort"] != "low" {
			t.Fatalf("summary = %v", summary)
		}
		rec, err := env.st.GetWorker(summary["id"].(string))
		if err != nil {
			t.Fatal(err)
		}
		if rec.ModelID != "deepseek-v4.1-flash" || !rec.OmpResolvedModel ||
			rec.ModelName != "DeepSeek V4.1 Flash 1214" || rec.Effort != "low" ||
			rec.Provider != "omp" || rec.ContextWindow != 0 {
			t.Fatalf("resolved record = %+v", rec)
		}
	})
	t.Run("explicit tier model", func(t *testing.T) {
		agents := &config.AgentsConfig{Omp: &config.OmpAgentsConfig{
			Good: config.OmpTierConfig{Model: "tier-explicit", Thinking: "max"},
		}}
		env := newAPIEnvWithOmpAndAgents(t, nil, &config.OmpConfig{Path: writeDummyOmp(t)}, agents)
		env.node.ompRoles = newOmpRoleCache(&fakeOmpRoleResolver{models: map[string]agent.OmpModelInfo{
			"tier-explicit": {Provider: "tier-prov", ModelID: "tier-real", ModelName: "Tier Display", Effort: "low", ContextWindow: 128_000},
		}}, time.Minute, time.Second)
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "omp-explicit-create", "projectId": "demo", "profileId": "omp-good", "title": "OMP explicit", "brief": "explicit brief",
		}, env.token)
		if status != 201 {
			t.Fatalf("create status=%d body=%s", status, raw)
		}
		summary := assertSummaryBoundary(t, raw)
		if summary["modelName"] != "Tier Display" || summary["effort"] != "max" {
			t.Fatalf("summary = %v", summary)
		}
		rec, err := env.st.GetWorker(summary["id"].(string))
		if err != nil {
			t.Fatal(err)
		}
		if rec.ModelID != "tier-explicit" || rec.OmpResolvedModel ||
			rec.ModelName != "Tier Display" || rec.Effort != "max" || rec.Provider != "omp" {
			t.Fatalf("explicit record = %+v", rec)
		}
	})
}
