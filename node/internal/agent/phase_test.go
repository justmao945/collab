package agent

import (
	"context"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func TestSummaryPhaseWaitingDuringProviderBackoff(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if atomic.AddInt32(&calls, 1) == 1 {
			return provider.Result{}, &provider.Error{
				Status: 429, Class: provider.ClassRateLimited, RetryAfter: 250 * time.Millisecond,
			}
		}
		return finalResult("Summary: recovered\nChanges: No changes\nVerification: Not run\nBlockers: None", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "retry phase", config.DefaultLimits())
	env.start()
	deadline := time.Now().Add(5 * time.Second)
	sawWaiting := false
	for time.Now().Before(deadline) {
		rec, err := env.st.GetWorker(env.id)
		if err != nil {
			t.Fatal(err)
		}
		summary := rec.Summary(time.Now().UTC())
		if summary.CurrentActivity == "Waiting" && summary.Phase == "waiting" {
			sawWaiting = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !sawWaiting {
		t.Fatal("never observed Waiting/waiting phase during retry backoff")
	}
	env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after retry")
	if atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("provider calls = %d, want 2", calls)
	}
	summary := doneSummary(t, env)
	if summary.Phase != "" || summary.CurrentActivity != "" {
		t.Fatalf("terminal summary phase/activity = %q/%q", summary.Phase, summary.CurrentActivity)
	}
	if summary.Tier != "good" || summary.Executor != "" || summary.Retries != 1 {
		t.Fatalf("summary = %+v", summary)
	}
}

func TestSummaryPhaseWorkingDuringToolExecution(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if atomic.AddInt32(&calls, 1) == 1 {
			return toolResult("call-sleep", "bash", map[string]any{"command": "sleep 0.2; echo done"}, "tool_calls"), nil
		}
		return finalResult("Summary: done\nChanges: No changes\nVerification: Not run\nBlockers: None", "stop"), nil
	})
	limits := config.DefaultLimits()
	limits.ToolTimeoutSeconds = 5
	env := newAgentEnv(t, streamer, "working phase", limits)
	env.start()
	deadline := time.Now().Add(5 * time.Second)
	sawWorking := false
	for time.Now().Before(deadline) {
		rec, err := env.st.GetWorker(env.id)
		if err != nil {
			t.Fatal(err)
		}
		summary := rec.Summary(time.Now().UTC())
		if summary.Phase == "working" && summary.CurrentActivity == "Running bash" {
			sawWorking = true
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !sawWorking {
		t.Fatal("never observed working phase during tool execution")
	}
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after working")
	if done.Result == "" {
		t.Fatal("empty result after successful final")
	}
}
