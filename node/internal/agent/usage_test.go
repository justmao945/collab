package agent

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func TestWorkerMixedReportedAndUnreportedUsageRounds(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			result := toolResult("call-read", "read", map[string]any{"path": "missing.txt"}, "tool_calls")
			result.Usage = provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10, CacheHitTokens: 20}
			result.GenerationMs = 500
			return result, nil
		}
		result := finalResult("done mixed", "stop")
		result.Usage = provider.Usage{}
		result.GenerationMs = 900
		return result, nil
	})
	env := newAgentEnv(t, streamer, "mixed usage", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after mixed usage")
	if done.Usage.Requests == nil || *done.Usage.Requests != 2 ||
		done.Usage.Input == nil || *done.Usage.Input != 100 ||
		done.Usage.Output == nil || *done.Usage.Output != 10 ||
		done.Usage.Cache == nil || *done.Usage.Cache != 20 ||
		done.Usage.Context == nil || *done.Usage.Context != 100 ||
		done.Usage.OutputRate == nil || *done.Usage.OutputRate != 20 {
		t.Fatalf("mixed usage = %+v", done.Usage)
	}
	stored, err := env.st.GetWorker(done.ID)
	if err != nil {
		t.Fatal(err)
	}
	if stored.UsageState.UsageRounds != 2 || stored.UsageState.ReportedRounds != 1 {
		t.Fatalf("persisted mixed usage state = %+v", stored.UsageState)
	}
	summary := stored.Summary(time.Now().UTC())
	if summary.Usage.Requests == nil || *summary.Usage.Requests != 2 ||
		summary.Usage.InputTokens == nil || *summary.Usage.InputTokens != 100 ||
		summary.Usage.OutputTokens == nil || *summary.Usage.OutputTokens != 10 ||
		summary.Usage.CachedInputTokens == nil || *summary.Usage.CachedInputTokens != 20 ||
		summary.Usage.ContextTokens == nil || *summary.Usage.ContextTokens != 100 ||
		summary.Usage.OutputTokensPerSecond == nil || *summary.Usage.OutputTokensPerSecond != 20 {
		t.Fatalf("summary mixed usage = %+v", summary.Usage)
	}
}

func TestWorkerFailedProviderRoundIsNotCountedInUsage(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			result := toolResult("call-read", "read", map[string]any{"path": "missing.txt"}, "tool_calls")
			result.Usage = provider.Usage{Reported: true, PromptTokens: 50, CompletionTokens: 5, CacheHitTokens: 0}
			result.GenerationMs = 500
			return result, nil
		}
		return provider.Result{}, errors.New("provider unavailable")
	})
	env := newAgentEnv(t, streamer, "failed provider round", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed after provider error")
	if done.Usage.Requests == nil || *done.Usage.Requests != 1 ||
		done.Usage.Input == nil || *done.Usage.Input != 50 ||
		done.Usage.Output == nil || *done.Usage.Output != 5 ||
		done.Usage.Context == nil || *done.Usage.Context != 50 {
		t.Fatalf("failed round should not be counted: %+v", done.Usage)
	}
	stored, err := env.st.GetWorker(done.ID)
	if err != nil {
		t.Fatal(err)
	}
	if stored.UsageState.UsageRounds != 1 || stored.UsageState.ReportedRounds != 1 ||
		stored.UsageState.Input != 50 || stored.UsageState.Output != 5 {
		t.Fatalf("persisted failed-round usage state = %+v", stored.UsageState)
	}
}
