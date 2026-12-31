package tools

import (
	"context"
	"strings"
	"testing"

	"collab/node/internal/model"
)

func TestTodoWriteValidationStateAndObserver(t *testing.T) {
	reg, _ := newRegistry(t, DefaultLimits())
	ctx := context.Background()
	var events []Event
	reg.SetObserver(func(ev Event) { events = append(events, ev) })

	body, out := runTool(t, reg, ctx, "todo_write", map[string]any{
		"items": []map[string]any{
			{"content": "  plan  ", "status": "completed"},
			{"content": "implement", "status": "in_progress"},
			{"content": "verify", "status": "pending"},
		},
	})
	if body["ok"] != true {
		t.Fatalf("todo_write = %v", body)
	}
	counts := body["counts"].(map[string]any)
	if counts["pending"] != float64(1) || counts["inProgress"] != float64(1) || counts["completed"] != float64(1) {
		t.Fatalf("counts = %v", counts)
	}
	if len(out.Todos) != 3 || out.Todos[0].Content != "plan" || out.Todos[1].Status != "in_progress" {
		t.Fatalf("outcome todos = %+v", out.Todos)
	}
	if len(events) != 1 || !events[0].TodosWrite || len(events[0].Todos) != 3 {
		t.Fatalf("observer events = %+v", events)
	}

	body, out = runTool(t, reg, ctx, "todo_write", map[string]any{"items": []map[string]any{}})
	if body["ok"] != true || out.Todos == nil || len(out.Todos) != 0 {
		t.Fatalf("clear todos = %v %+v", body, out)
	}

	bad := []map[string]any{
		{},
		{"items": []map[string]any{{"content": "", "status": "pending"}}},
		{"items": []map[string]any{{"content": strings.Repeat("x", 201), "status": "pending"}}},
		{"items": []map[string]any{{"content": "x", "status": "bogus"}}},
	}
	many := make([]map[string]any, 51)
	for i := range many {
		many[i] = map[string]any{"content": "step", "status": "pending"}
	}
	bad = append(bad, map[string]any{"items": many})
	for i, args := range bad {
		body, out = runTool(t, reg, ctx, "todo_write", args)
		if body["ok"] != false || out.Todos != nil {
			t.Fatalf("bad case %d accepted: %v %+v", i, body, out)
		}
	}
	if !model.IsIdempotentBarrierTool("todo_write") || model.IsReadOnlyTool("todo_write") || !model.IsReplayableTool("todo_write") {
		t.Fatal("todo_write classification is wrong")
	}
	for _, name := range []string{"web_fetch", "web_search"} {
		if !model.IsReadOnlyTool(name) {
			t.Fatalf("%s should be read-only", name)
		}
	}
}

func TestRegistryDefinitionsFilterWebTools(t *testing.T) {
	plain, err := NewWithOptions(t.TempDir(), DefaultLimits(), Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer plain.Close()
	listed := map[string]bool{}
	for _, def := range plain.Definitions() {
		listed[def.Function.Name] = true
	}
	if listed["web_search"] || listed["web_fetch"] {
		t.Fatalf("unexpected web tools with no config: %v", listed)
	}
	if !listed["todo_write"] || !listed["rename"] || !listed["delete"] {
		t.Fatalf("missing new tools: %v", listed)
	}
	all := map[string]bool{}
	for _, def := range Definitions() {
		all[def.Function.Name] = true
	}
	if !all["web_search"] || !all["web_fetch"] {
		t.Fatalf("Definitions should include all schemas: %v", all)
	}
	withWeb, err := NewWithOptions(t.TempDir(), DefaultLimits(), Options{Web: &WebOptions{
		SearchProvider: "searxng", SearchEndpoint: "http://127.0.0.1:9", FetchEnabled: true,
	}})
	if err != nil {
		t.Fatal(err)
	}
	defer withWeb.Close()
	listed = map[string]bool{}
	for _, def := range withWeb.Definitions() {
		listed[def.Function.Name] = true
	}
	if !listed["web_search"] || !listed["web_fetch"] {
		t.Fatalf("configured web tools missing: %v", listed)
	}
}
