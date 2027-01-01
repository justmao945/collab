package tools

import (
	"context"
	"strings"
	"testing"

	"collab/node/internal/model"
)

func TestTodoReadWriteValidationAndObserver(t *testing.T) {
	reg, _ := newRegistry(t, DefaultLimits())
	ctx := context.Background()
	var events []Event
	reg.SetObserver(func(ev Event) { events = append(events, ev) })

	items := []map[string]any{
		{"content": "  plan  ", "status": "completed"},
		{"content": "implement", "status": "in_progress"},
		{"content": "verify", "status": "pending"},
	}
	body, out := runTool(t, reg, ctx, "todo", map[string]any{"action": "write", "items": items})
	if body["ok"] != true {
		t.Fatalf("todo write = %v", body)
	}
	counts := body["counts"].(map[string]any)
	if counts["pending"] != float64(1) || counts["inProgress"] != float64(1) ||
		counts["completed"] != float64(1) || counts["total"] != float64(3) {
		t.Fatalf("counts = %v", counts)
	}
	if len(out.Todos) != 3 || out.Todos[0].Content != "plan" || out.Todos[1].Status != "in_progress" {
		t.Fatalf("outcome todos = %+v", out.Todos)
	}
	if len(events) != 1 || !events[0].TodosWrite || events[0].Tool != "todo" || len(events[0].Todos) != 3 {
		t.Fatalf("observer events = %+v", events)
	}

	// read returns the seeded/current list with counts and current item.
	body, out = runTool(t, reg, ctx, "todo", map[string]any{"action": "read"})
	if body["ok"] != true || body["current"] != "implement" {
		t.Fatalf("todo read = %v", body)
	}
	readItems, _ := body["items"].([]any)
	if len(readItems) != 3 || out.Todos != nil {
		t.Fatalf("read items=%v outcome=%+v", body["items"], out)
	}
	if !events[1].TodosWrite == false || events[1].Tool != "todo" {
		t.Fatalf("read observer event = %+v", events[1])
	}

	// Clear write and then read returns an empty array, not null.
	body, out = runTool(t, reg, ctx, "todo", map[string]any{"action": "write", "items": []map[string]any{}})
	if body["ok"] != true || out.Todos == nil || len(out.Todos) != 0 {
		t.Fatalf("clear todos = %v %+v", body, out)
	}
	body, _ = runTool(t, reg, ctx, "todo", map[string]any{"action": "read"})
	if body["ok"] != true || body["current"] != "" {
		t.Fatalf("read cleared = %v", body)
	}
	if items, ok := body["items"].([]any); !ok || len(items) != 0 {
		t.Fatalf("cleared items = %v", body["items"])
	}

	bad := []map[string]any{
		{},
		{"action": "bogus"},
		{"action": "write"},
		{"action": "write", "items": []map[string]any{{"content": "", "status": "pending"}}},
		{"action": "write", "items": []map[string]any{{"content": strings.Repeat("x", 201), "status": "pending"}}},
		{"action": "write", "items": []map[string]any{{"content": "x", "status": "bogus"}}},
	}
	many := make([]map[string]any, 51)
	for i := range many {
		many[i] = map[string]any{"content": "step", "status": "pending"}
	}
	bad = append(bad, map[string]any{"action": "write", "items": many})
	for i, args := range bad {
		body, out = runTool(t, reg, ctx, "todo", args)
		if body["ok"] != false || out.Todos != nil {
			t.Fatalf("bad case %d accepted: %v %+v", i, body, out)
		}
	}
	if !model.IsIdempotentBarrierTool("todo") || model.IsReadOnlyTool("todo") || !model.IsReplayableTool("todo") {
		t.Fatal("todo classification is wrong")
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
	if !listed["todo"] || !listed["rename"] || !listed["delete"] {
		t.Fatalf("missing new tools: %v", listed)
	}
	all := map[string]bool{}
	for _, def := range Definitions() {
		all[def.Function.Name] = true
	}
	if !all["web_search"] || !all["web_fetch"] || !all["todo"] {
		t.Fatalf("Definitions schemas = %v", all)
	}
	var schema map[string]any
	for _, def := range Definitions() {
		if def.Function.Name == "todo" {
			schema = def.Function.Parameters
		}
	}
	props := schema["properties"].(map[string]any)
	action := props["action"].(map[string]any)
	enum, _ := action["enum"].([]string)
	if len(enum) != 2 || enum[0] != "read" || enum[1] != "write" {
		t.Fatalf("todo action enum = %v", action)
	}
	required, _ := schema["required"].([]string)
	if len(required) != 1 || required[0] != "action" {
		t.Fatalf("todo required = %v", schema["required"])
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
