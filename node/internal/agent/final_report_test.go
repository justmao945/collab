package agent

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func TestTodoToolFixtureResumesAndReplays(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if atomic.AddInt32(&calls, 1) == 1 {
			return finalResult("Summary: replayed\nChanges: No changes\nVerification: Not run\nBlockers: None", "stop"), nil
		}
		return finalResult("unexpected extra call", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "fixture brief", config.DefaultLimits())
	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec.Status = "running"
	rec.Turn = 1
	rec.StartedAt = now
	rec.CurrentActivity = "Thinking"
	wc := &model.WorkerContext{
		Messages: []model.ContextMessage{
			{Role: "system", Content: "sys"},
			{Role: "user", Content: "fixture brief"},
			{Role: "assistant", ToolCalls: []model.ContextToolCall{{
				ID: "fixture-todo", Type: "function",
				Function: model.ContextToolFunction{
					Name:      "todo",
					Arguments: `{"action":"write","items":[{"content":"old step","status":"completed"}]}`,
				},
			}}},
		},
		ToolCalls: []model.WorkerToolCall{{
			AssistantOrdinal: 2, CallIndex: 0, CallID: "fixture-todo",
			ToolName: "todo", State: model.ToolCallPending, ResultOrdinal: -1,
		}},
		AwaitingModel: false,
	}
	reopenWithFixture(t, env, rec, wc)
	recoverEnv(t, env, streamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after todo replay")
	if done.Result != "Summary: replayed\nChanges: No changes\nVerification: Not run\nBlockers: None" {
		t.Fatalf("result = %q", done.Result)
	}
	if len(done.Todos) != 1 || done.Todos[0].Content != "old step" || done.Todos[0].Status != "completed" {
		t.Fatalf("todos = %+v", done.Todos)
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1", calls)
	}
}

func TestFinalReportGuaranteeNormalEmptyAndToolCallPaths(t *testing.T) {
	t.Run("normal report adds zero provider calls", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			atomic.AddInt32(&calls, 1)
			return finalResult("Summary: done\nChanges: a.go\nVerification: go test\nBlockers: None", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "normal brief", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle normal")
		if done.Result != "Summary: done\nChanges: a.go\nVerification: go test\nBlockers: None" {
			t.Fatalf("result = %q", done.Result)
		}
		if atomic.LoadInt32(&calls) != 1 {
			t.Fatalf("provider calls = %d, want 1", calls)
		}
	})

	for name, first := range map[string]provider.Message{
		"empty":          {Role: "assistant"},
		"whitespace":     {Role: "assistant", Content: " \n\t "},
		"reasoning-only": {Role: "assistant", ReasoningContent: "internal reasoning"},
	} {
		t.Run("forced report recovers "+name, func(t *testing.T) {
			var calls int32
			var secondMessages []provider.Message
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				n := atomic.AddInt32(&calls, 1)
				if n == 1 {
					return provider.Result{Message: first, Usage: provider.Usage{Reported: true, PromptTokens: 10, CompletionTokens: 1}, FinishReason: "stop"}, nil
				}
				secondMessages = append([]provider.Message(nil), req.Messages...)
				return finalResult("Summary: recovered\nChanges: No changes\nVerification: Not run\nBlockers: None", "stop"), nil
			})
			env := newAgentEnv(t, streamer, "empty final brief", config.DefaultLimits())
			env.start()
			done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle recovered")
			if done.Result != "Summary: recovered\nChanges: No changes\nVerification: Not run\nBlockers: None" {
				t.Fatalf("result = %q", done.Result)
			}
			if atomic.LoadInt32(&calls) != 2 {
				t.Fatalf("provider calls = %d, want 2", calls)
			}
			last := secondMessages[len(secondMessages)-1]
			if last.Role != "user" || last.Content != finalReportMarker {
				t.Fatalf("forced round last message = %+v", last)
			}
		})
	}

	t.Run("forced report falling back to empty final", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			n := atomic.AddInt32(&calls, 1)
			if n == 1 {
				return provider.Result{Message: provider.Message{Role: "assistant", Content: ""}, FinishReason: "stop"}, nil
			}
			return provider.Result{Message: provider.Message{Role: "assistant", ReasoningContent: "still only reasoning"}, FinishReason: "stop"}, nil
		})
		env := newAgentEnv(t, streamer, "fallback brief BRIEF_SECRET", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle fallback")
		if !strings.HasPrefix(done.Result, "[final report unavailable: model ended without a final assistant message]") {
			t.Fatalf("fallback result = %q", done.Result)
		}
		for _, want := range []string{
			"Status: idle (turn 2)",
			"Summary: 0/0 todos complete; current: none",
			"Changed paths: none",
			"Verification: 0 evidence item(s)",
			"Tools: none",
			"Blockers: none",
		} {
			if !strings.Contains(done.Result, want) {
				t.Fatalf("fallback missing %q:\n%s", want, done.Result)
			}
		}
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("provider calls = %d, want 2", calls)
		}
		if strings.Contains(done.Result, "BRIEF_SECRET") {
			t.Fatalf("fallback leaked brief: %s", done.Result)
		}
		raw, err := os.ReadFile(filepath.Join(env.st.CanonicalDataDir(), "tasks", env.id+".jsonl"))
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(string(raw), "final report unavailable") {
			t.Fatalf("fallback result missing from task JSONL: %s", raw)
		}
		digest, err := env.st.WorkerResultDigest(env.id)
		if err != nil || digest.Result == "" {
			t.Fatalf("digest result = %q err=%v", digest.Result, err)
		}
	})

	t.Run("forced report returning tool calls is not executed", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			n := atomic.AddInt32(&calls, 1)
			if n == 1 {
				return provider.Result{Message: provider.Message{Role: "assistant", Content: "   "}, FinishReason: "stop"}, nil
			}
			return toolResult("call-forbidden", "write", map[string]any{
				"path": "forbidden.txt", "content": "must not write",
			}, "tool_calls"), nil
		})
		env := newAgentEnv(t, streamer, "tool call after marker", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after forced tool call")
		if !strings.HasPrefix(done.Result, "[final report unavailable") {
			t.Fatalf("result = %q", done.Result)
		}
		if _, err := os.Stat(filepath.Join(env.root, "forbidden.txt")); !os.IsNotExist(err) {
			t.Fatalf("forced-round tool executed: %v", err)
		}
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("provider calls = %d, want 2", calls)
		}
	})
}

func TestFallbackReportExcludesSensitiveInternals(t *testing.T) {
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w-fallback", Title: "Fallback task", Status: "idle", Turn: 7,
			Brief: "BRIEF_SECRET_VALUE",
			Todos: []model.WorkerTodo{
				{Content: "first", Status: "completed"},
				{Content: "current token=sk-secret-value-12345", Status: "in_progress"},
			},
			ChangedPaths: []string{"/etc/passwd", "safe/rel.go", "safe/rel.go", "../escape.go"},
			TestEvidence: []string{"go test ./..."},
			Error:        "failed at /home/alice/private/file provider key=sk-secret-value-12345",
		},
		ProfilePrompt: "PROMPT_SECRET_VALUE",
		ToolStats: []model.ToolStat{
			{Name: "read", Count: 3},
			{Name: "edit", Count: 1},
		},
	}
	got := fallbackReport(rec)
	if len(got) > maxFallbackBytes {
		t.Fatalf("fallback length = %d", len(got))
	}
	for _, want := range []string{
		"Status: idle (turn 7)",
		"Summary: 1/2 todos complete; current: current token=[redacted]",
		"Changed paths: safe/rel.go, ../escape.go",
		"Verification: 1 evidence item(s)",
		"Tools: read:3, edit:1",
		"Blockers: failed at [path] provider key=[redacted]",
	} {
		if !strings.Contains(got, want) {
			t.Fatalf("fallback missing %q:\n%s", want, got)
		}
	}
	for _, forbidden := range []string{
		"BRIEF_SECRET_VALUE", "PROMPT_SECRET_VALUE", "sk-secret-value-12345",
		"/etc/passwd", "/home/alice", "tool output", "reasoning",
	} {
		if strings.Contains(got, forbidden) {
			t.Fatalf("fallback leaked %q:\n%s", forbidden, got)
		}
	}

	// More than 20 changed paths and 8 tools stay bounded and relative.
	rec.ChangedPaths = rec.ChangedPaths[:0]
	for i := range 30 {
		rec.ChangedPaths = append(rec.ChangedPaths, "/abs/"+strings.Repeat("p", i+1))
	}
	rec.ChangedPaths = append(rec.ChangedPaths, "a.go")
	rec.ToolStats = rec.ToolStats[:0]
	for i := range 20 {
		rec.ToolStats = append(rec.ToolStats, model.ToolStat{Name: "tool-" + string(rune('a'+i)), Count: i + 1})
	}
	got = fallbackReport(rec)
	if !strings.Contains(got, "Changed paths: a.go") {
		t.Fatalf("relative path missing:\n%s", got)
	}
	toolsLine := ""
	for _, line := range strings.Split(got, "\n") {
		if strings.HasPrefix(line, "Tools: ") {
			toolsLine = strings.TrimPrefix(line, "Tools: ")
		}
	}
	if len(strings.Split(toolsLine, ", ")) != maxFallbackToolNames {
		t.Fatalf("tools line not capped: %q", toolsLine)
	}
}

func TestRoundCapForcesReportThenFallback(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		switch n {
		case 1, 2:
			return toolResult("call-"+string(rune('0'+n)), "read", map[string]any{"path": "missing.txt"}, "tool_calls"), nil
		default:
			return toolResult("call-forbidden", "write", map[string]any{
				"path": "forbidden.txt", "content": "must not write",
			}, "tool_calls"), nil
		}
	})
	env := newAgentEnv(t, streamer, "round cap brief", config.DefaultLimits())
	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec.Status = "running"
	rec.Turn = maxModelRounds - 1
	rec.StartedAt = now
	rec.CurrentActivity = "Thinking"
	wc := &model.WorkerContext{
		Messages: []model.ContextMessage{
			{Role: "system", Content: "sys"},
			{Role: "user", Content: "round cap brief"},
		},
		AwaitingModel: true,
	}
	reopenWithFixture(t, env, rec, wc)
	recoverEnv(t, env, streamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after round cap")
	if done.Turn != maxModelRounds+1 {
		t.Fatalf("turn = %d, want %d", done.Turn, maxModelRounds+1)
	}
	if !strings.HasPrefix(done.Result, "[final report unavailable") {
		t.Fatalf("result = %q", done.Result)
	}
	if atomic.LoadInt32(&calls) != 3 {
		t.Fatalf("provider calls = %d, want 3", calls)
	}
	if _, err := os.Stat(filepath.Join(env.root, "forbidden.txt")); !os.IsNotExist(err) {
		t.Fatalf("forced-round tool executed after cap: %v", err)
	}
}
