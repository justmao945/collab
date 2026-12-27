package agent

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func TestRecoveryQueuedAbortAfterRecoverStaysCancelled(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("should not run", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "queued abort after recover", config.DefaultLimits())
	entered := make(chan struct{})
	release := make(chan struct{})
	env.sup.beforeStartHook = func() {
		close(entered)
		<-release
	}
	if changed, err := env.st.PlanWorkerRecovery(time.Now()); err != nil || len(changed) != 0 {
		t.Fatalf("plan queued = %+v err=%v", changed, err)
	}
	if err := env.sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	select {
	case <-entered:
	case <-time.After(5 * time.Second):
		t.Fatal("recovered queued runtime did not reach start hook")
	}
	worker, err := env.sup.Abort(context.Background(), env.id)
	if err != nil || worker.Status != "cancelled" {
		t.Fatalf("abort recovered queued = %+v err=%v", worker, err)
	}
	close(release)
	waitRuntimeGone(t, env.sup)
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatalf("cancelled recovered queued worker called provider: %d", calls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" || rec.Turn != 0 {
		t.Fatalf("cancelled recovered worker = %+v err=%v", rec.Worker, err)
	}
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 0 {
		t.Fatalf("second plan = %+v err=%v", changed, err)
	}
	sup2 := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup2
	if err := sup2.Recover(); err != nil {
		t.Fatalf("Recover second: %v", err)
	}
	time.Sleep(100 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatalf("cancelled worker revived after second recover: %d", calls)
	}
}

func TestRecoveryToolStartRecordedReadOnlyRetriesAndWriteInterrupts(t *testing.T) {
	t.Run("read-only retries", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return toolResult("call-read", "read", map[string]any{"path": "data.txt"}, "tool_calls"), nil
			}
			return finalResult("done", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "read started", config.DefaultLimits())
		if err := os.WriteFile(filepath.Join(env.root, "data.txt"), []byte("hello"), 0o600); err != nil {
			t.Fatal(err)
		}
		env.sup.testCrash = func(stage string) bool { return stage == "tool_start_recorded" }
		env.start()
		waitRuntimeGone(t, env.sup)
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].ToolName != "read" {
			t.Fatalf("read tool_start_recorded ledger = %+v err=%v", wc, err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after read retry")
		if done.Result != "done" || done.Turn != 2 || atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("read recovery = %+v calls=%d", done, calls)
		}
	})

	t.Run("write interrupts without execution", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			atomic.AddInt32(&calls, 1)
			return toolResult("call-write", "write", map[string]any{"path": "created.txt", "content": "x"}, "tool_calls"), nil
		})
		env := newAgentEnv(t, streamer, "write started", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "tool_start_recorded" }
		env.start()
		waitRuntimeGone(t, env.sup)
		changed, err := env.st.PlanWorkerRecovery(time.Now())
		if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" ||
			!strings.Contains(changed[0].Error, "write") || !strings.Contains(changed[0].Error, "unknown side effects") {
			t.Fatalf("write recovery plan = %+v err=%v", changed, err)
		}
		if _, err := os.Stat(filepath.Join(env.root, "created.txt")); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("write executed before crash hook: %v", err)
		}
		sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
		env.sup = sup
		if err := sup.Recover(); err != nil {
			t.Fatalf("Recover: %v", err)
		}
		time.Sleep(100 * time.Millisecond)
		if atomic.LoadInt32(&calls) != 1 {
			t.Fatalf("provider calls = %d, want 1", calls)
		}
		if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("interrupted context = %v", err)
		}
	})
}
