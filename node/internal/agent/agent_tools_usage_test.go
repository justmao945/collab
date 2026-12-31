package agent

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func TestStaleRuntimeCannotResurrectExternallyCancelledQueuedWorker(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("must not run", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "stale queued runtime", config.DefaultLimits())
	entered := make(chan struct{})
	release := make(chan struct{})
	env.sup.beforeStartHook = func() {
		close(entered)
		<-release
	}
	env.start()
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("worker runtime did not reach start barrier")
	}
	worker, applied, err := env.st.CancelQueuedWorker(env.id)
	if err != nil || !applied || worker.Status != "cancelled" || worker.StartedAt != "" || worker.FinishedAt == "" {
		t.Fatalf("conditional queued cancellation = %+v applied=%v err=%v", worker, applied, err)
	}
	close(release)
	env.waitRuntimeGone()
	env.sup.Shutdown()
	if got := atomic.LoadInt32(&calls); got != 0 {
		t.Fatalf("stale runtime called provider %d times after durable cancellation", got)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" || rec.Turn != 0 || rec.CurrentActivity != "" || rec.StartedAt != "" || rec.FinishedAt == "" {
		t.Fatalf("worker after stale runtime exit = %+v err=%v", rec.Worker, err)
	}
}

func TestZeroArgumentToolCallArgumentsNormalizeToEmptyObject(t *testing.T) {
	for name, args := range map[string]string{
		"empty": "",
		"null":  "null",
	} {
		t.Run(name, func(t *testing.T) {
			var calls int32
			var mu sync.Mutex
			var finalMessages []provider.Message
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				n := atomic.AddInt32(&calls, 1)
				if n == 1 {
					return provider.Result{
						Message: provider.Message{Role: "assistant", ToolCalls: []provider.ToolCall{{
							ID: "call-list", Type: "function",
							Function: provider.ToolCallFunction{Name: "list", Arguments: args},
						}}},
						Usage:        provider.Usage{Reported: true, PromptTokens: 10, CompletionTokens: 5},
						FinishReason: "tool_calls",
					}, nil
				}
				mu.Lock()
				finalMessages = append([]provider.Message(nil), req.Messages...)
				mu.Unlock()
				return finalResult("zero-arg tool completed", "stop"), nil
			})
			env := newAgentEnv(t, streamer, "zero argument list", config.DefaultLimits())
			env.start()
			worker := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after zero-arg tool")
			if worker.Result != "zero-arg tool completed" || worker.Error != "" || atomic.LoadInt32(&calls) != 2 {
				t.Fatalf("worker=%+v calls=%d", worker, calls)
			}
			mu.Lock()
			messages := append([]provider.Message(nil), finalMessages...)
			mu.Unlock()
			var toolContent string
			for _, message := range messages {
				if message.Role == "tool" {
					toolContent = message.Content
				}
			}
			var body map[string]any
			if toolContent == "" || json.Unmarshal([]byte(toolContent), &body) != nil {
				t.Fatalf("missing list tool result in final request: %+v", messages)
			}
			if body["ok"] != true {
				t.Fatalf("zero-arg list did not execute successfully: %#v", body)
			}
			if _, ok := body["entries"]; !ok {
				t.Fatalf("zero-arg list result missing entries: %#v", body)
			}
		})
	}
}

func TestMalformedToolArgumentsFailRoundWithoutExecution(t *testing.T) {
	cases := map[string]struct {
		args   string
		finish string
		want   string
	}{
		"truncated object": {args: `{"path":"truncated.txt","content":"x"`, finish: "tool_calls", want: "arguments"},
		"array":            {args: `[]`, finish: "tool_calls", want: "arguments"},
		"string":           {args: `"path"`, finish: "tool_calls", want: "arguments"},
		"missing finish":   {args: `{"path":"truncated.txt","content":"x"}`, finish: "", want: "finish_reason"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			var calls int32
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				atomic.AddInt32(&calls, 1)
				return provider.Result{
					Message: provider.Message{Role: "assistant", ToolCalls: []provider.ToolCall{{
						ID: "call-1", Type: "function",
						Function: provider.ToolCallFunction{Name: "write", Arguments: tc.args},
					}}},
					Usage:        provider.Usage{Reported: true, PromptTokens: 10, CompletionTokens: 5},
					FinishReason: tc.finish,
				}, nil
			})
			env := newAgentEnv(t, streamer, "malformed tool call", config.DefaultLimits())
			env.start()
			worker := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed malformed tool call")
			if atomic.LoadInt32(&calls) != 1 {
				t.Fatalf("provider calls = %d", calls)
			}
			if !strings.Contains(worker.Error, tc.want) {
				t.Fatalf("worker error = %q, want substring %q", worker.Error, tc.want)
			}
			if _, err := os.Stat(filepath.Join(env.root, "truncated.txt")); !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("malformed tool call wrote a file: %v", err)
			}
		})
	}
}

func TestWorkerUsageSpeedContextAndTimingPersist(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			result := toolResult("call-1", "read", map[string]any{"path": "missing.txt"}, "tool_calls")
			result.Usage = provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10, CacheHitTokens: 20}
			result.GenerationMs = 500
			return result, nil
		}
		result := finalResult("done with metrics", "stop")
		result.Usage = provider.Usage{Reported: true, PromptTokens: 150, CompletionTokens: 30, CacheHitTokens: 30}
		result.GenerationMs = 1000
		return result, nil
	})
	env := newAgentEnv(t, streamer, "metrics task", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle with usage")
	if done.Usage.Input == nil || *done.Usage.Input != 250 ||
		done.Usage.Output == nil || *done.Usage.Output != 40 ||
		done.Usage.Cache == nil || *done.Usage.Cache != 50 ||
		done.Usage.Requests == nil || *done.Usage.Requests != 2 ||
		done.Usage.CacheRate == nil || *done.Usage.CacheRate != 20 {
		t.Fatalf("cumulative usage = %+v", done.Usage)
	}
	if done.Usage.Context == nil || *done.Usage.Context != 150 {
		t.Fatalf("latest context = %v, want 150", done.Usage.Context)
	}
	if done.Usage.OutputRate == nil {
		t.Fatal("outputRate is absent after measurable rounds")
	}
	if rate := *done.Usage.OutputRate; rate < 26.66 || rate > 26.67 {
		t.Fatalf("outputRate = %v, want (10+30)/(1.5s) = 26.666...", rate)
	}
	if done.ContextWindow != 1_000_000 {
		t.Fatalf("contextWindow = %d", done.ContextWindow)
	}
	if done.StartedAt == "" || done.FinishedAt == "" {
		t.Fatalf("timing = started %q finished %q", done.StartedAt, done.FinishedAt)
	}
	started, err := time.Parse(time.RFC3339Nano, done.StartedAt)
	if err != nil {
		t.Fatalf("startedAt = %q: %v", done.StartedAt, err)
	}
	finished, err := time.Parse(time.RFC3339Nano, done.FinishedAt)
	if err != nil {
		t.Fatalf("finishedAt = %q: %v", done.FinishedAt, err)
	}
	if finished.Before(started) {
		t.Fatalf("finishedAt %v before startedAt %v", finished, started)
	}
	stored, err := env.st.GetWorker(done.ID)
	if err != nil {
		t.Fatal(err)
	}
	if stored.UsageState.UsageRounds != 2 || stored.UsageState.ReportedRounds != 2 ||
		stored.UsageState.GenerationMs != 1500 || stored.UsageState.MeasuredTokens != 40 ||
		stored.ContextWindow != 1_000_000 {
		t.Fatalf("persisted usage state = %+v", stored.UsageState)
	}
}

func TestWorkerUsageOmittedStaysUnavailable(t *testing.T) {
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		result := finalResult("no usage", "stop")
		result.Usage = provider.Usage{}
		result.GenerationMs = 1500
		return result, nil
	})
	env := newAgentEnv(t, streamer, "omitted usage", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle without usage")
	if done.Usage.Requests == nil || *done.Usage.Requests != 1 ||
		done.Usage.Input != nil || done.Usage.Output != nil || done.Usage.Cache != nil ||
		done.Usage.CacheRate != nil || done.Usage.Context != nil || done.Usage.OutputRate != nil {
		t.Fatalf("usage tokens should stay unavailable while requests counts the round: %+v", done.Usage)
	}
	stored, err := env.st.GetWorker(done.ID)
	if err != nil {
		t.Fatal(err)
	}
	if stored.UsageState.UsageRounds != 1 || stored.UsageState.ReportedRounds != 0 {
		t.Fatalf("usage round discriminator = %+v", stored.UsageState)
	}
	if done.ContextWindow != 1_000_000 || done.StartedAt == "" || done.FinishedAt == "" {
		t.Fatalf("non-usage metrics should still be real: %+v", done)
	}
}

func TestWorkerOutputRateIgnoresRoundsWithoutMeasurableTiming(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			result := toolResult("call-1", "read", map[string]any{"path": "missing.txt"}, "tool_calls")
			result.Usage = provider.Usage{Reported: true, PromptTokens: 80, CompletionTokens: 10}
			result.GenerationMs = 0
			return result, nil
		}
		result := finalResult("timed", "stop")
		result.Usage = provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10}
		result.GenerationMs = 500
		return result, nil
	})
	env := newAgentEnv(t, streamer, "unmeasurable first round", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle with partial timing")
	if done.Usage.Requests == nil || *done.Usage.Requests != 2 ||
		done.Usage.Input == nil || *done.Usage.Input != 180 ||
		done.Usage.Output == nil || *done.Usage.Output != 20 {
		t.Fatalf("totals = %+v", done.Usage)
	}
	if done.Usage.Context == nil || *done.Usage.Context != 100 {
		t.Fatalf("context = %v, want 100", done.Usage.Context)
	}
	if done.Usage.OutputRate == nil || *done.Usage.OutputRate != 20 {
		t.Fatalf("outputRate = %v, want only the measurable round's 10/0.5s = 20", done.Usage.OutputRate)
	}
}
