package agent

import (
	"context"
	"encoding/json"
	"strings"
	"sync/atomic"
	"testing"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func TestTodoReadSeededFromRecordAndUpdatedByWrites(t *testing.T) {
	var calls int32
	var toolResults []string
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		for _, m := range req.Messages {
			if m.Role == "tool" && !strings.Contains(strings.Join(toolResults, "\x00"), m.ToolCallID) {
				toolResults = append(toolResults, m.ToolCallID+"\x01"+m.Content)
			}
		}
		n := atomic.AddInt32(&calls, 1)
		switch n {
		case 1:
			return toolResult("call-read-1", "todo", map[string]any{"action": "read"}, "tool_calls"), nil
		case 2:
			return toolResult("call-write", "todo", map[string]any{
				"action": "write",
				"items":  []map[string]any{{"content": "new step", "status": "in_progress"}},
			}, "tool_calls"), nil
		case 3:
			return toolResult("call-read-2", "todo", map[string]any{"action": "read"}, "tool_calls"), nil
		default:
			return finalResult("Summary: done\nChanges: No changes\nVerification: Not run\nBlockers: None", "stop"), nil
		}
	})
	env := newAgentEnv(t, streamer, "todo read seed brief", config.DefaultLimits())
	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	rec.Todos = []model.WorkerTodo{{Content: "seed step", Status: "pending"}}
	if err := env.st.UpdateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after todo read/write")
	if done.Result == "" {
		t.Fatal("empty result")
	}
	bodyFor := func(id string) map[string]any {
		for _, entry := range toolResults {
			parts := strings.SplitN(entry, "\x01", 2)
			if parts[0] == id {
				var body map[string]any
				if err := json.Unmarshal([]byte(parts[1]), &body); err != nil {
					t.Fatalf("tool %s output not JSON: %q", id, parts[1])
				}
				return body
			}
		}
		t.Fatalf("missing tool result %s in %v", id, toolResults)
		return nil
	}
	first := bodyFor("call-read-1")
	if first["ok"] != true || first["current"] != "seed step" {
		t.Fatalf("seeded read = %v", first)
	}
	items, _ := first["items"].([]any)
	if len(items) != 1 || items[0].(map[string]any)["content"] != "seed step" {
		t.Fatalf("seeded read items = %v", first["items"])
	}
	if counts := first["counts"].(map[string]any); counts["total"] != float64(1) {
		t.Fatalf("seeded read counts = %v", counts)
	}
	second := bodyFor("call-read-2")
	if second["ok"] != true || second["current"] != "new step" {
		t.Fatalf("read after write = %v", second)
	}
	if len(done.Todos) != 1 || done.Todos[0].Content != "new step" {
		t.Fatalf("persisted todos = %+v", done.Todos)
	}
	summary := doneSummary(t, env)
	if summary.CurrentTodo != "new step" || summary.TodoCounts.InProgress != 1 || summary.TodoCounts.Pending != 0 {
		t.Fatalf("summary todos = %+v current=%q", summary.TodoCounts, summary.CurrentTodo)
	}
	stored, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	if len(stored.ToolStats) == 0 {
		t.Fatalf("tool stats missing: %+v", stored.ToolStats)
	}
	totalTodo := 0
	for _, st := range stored.ToolStats {
		if st.Name == "todo" {
			totalTodo += st.Count
		}
	}
	if totalTodo != 3 {
		t.Fatalf("tool stats = %+v, want 3 todo calls", stored.ToolStats)
	}
}
