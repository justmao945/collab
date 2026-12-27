package agent

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func TestRecoveryFinalAssistantFinalizesWithoutProviderOrSteerStartsNextRound(t *testing.T) {
	t.Run("no extra provider call", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			atomic.AddInt32(&calls, 1)
			return finalResult("final answer", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "finalize from persistence", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "before_finalize" }
		env.start()
		waitRuntimeGone(t, env.sup)
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || wc.AwaitingModel || len(wc.Messages) != 3 || wc.Messages[2].Role != "assistant" || wc.Messages[2].Content != "final answer" {
			t.Fatalf("final persisted context = %+v err=%v", wc, err)
		}
		changed := recoverEnv(t, env, streamer)
		if len(changed) != 1 || changed[0].Status != "running" {
			t.Fatalf("plan final recovery = %+v", changed)
		}
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle from persisted final")
		if done.Result != "final answer" || done.Turn != 1 || done.Error != "" {
			t.Fatalf("worker = %+v", done)
		}
		if atomic.LoadInt32(&calls) != 1 {
			t.Fatalf("provider calls = %d, want 1", calls)
		}
	})

	t.Run("pending steer at final boundary triggers next round", func(t *testing.T) {
		var calls int32
		var mu sync.Mutex
		var requests []provider.Request
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			n := atomic.AddInt32(&calls, 1)
			mu.Lock()
			requests = append(requests, req)
			mu.Unlock()
			if n == 1 {
				return finalResult("first final", "stop"), nil
			}
			return finalResult("second final", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "final plus steer", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "before_finalize" }
		env.start()
		waitRuntimeGone(t, env.sup)
		if _, err := env.st.AcceptWorkerSteer("steer-at-final", env.id, "follow up"); err != nil {
			t.Fatalf("accept post-crash steer: %v", err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after final steer")
		if done.Result != "second final" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("provider calls = %d, want 2", calls)
		}
		steers, err := env.st.ListWorkerSteers(env.id)
		if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
			t.Fatalf("steer state = %+v err=%v", steers, err)
		}
		mu.Lock()
		defer mu.Unlock()
		if len(requests[1].Messages) != 4 || requests[1].Messages[3].Role != "user" || requests[1].Messages[3].Content != "follow up" {
			t.Fatalf("second round messages = %+v", requests[1].Messages)
		}
	})

	t.Run("crash after applied steer does not duplicate message or event", func(t *testing.T) {
		started := make(chan struct{})
		release := make(chan struct{})
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				close(started)
				<-release
				return finalResult("first final", "stop"), nil
			}
			return finalResult("after crash", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "steer crash", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "steer_applied" }
		env.start()
		select {
		case <-started:
		case <-time.After(5 * time.Second):
			t.Fatal("stream did not start")
		}
		if _, err := env.sup.Steer(context.Background(), env.id, "steer-crash", "applied before crash"); err != nil {
			t.Fatalf("steer: %v", err)
		}
		close(release)
		waitRuntimeGone(t, env.sup)
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.Messages) != 4 || wc.Messages[3].Role != "user" || wc.Messages[3].Content != "applied before crash" {
			t.Fatalf("applied steer context = %+v err=%v", wc, err)
		}
		steers, err := env.st.ListWorkerSteers(env.id)
		if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
			t.Fatalf("steer before recovery = %+v err=%v", steers, err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after steer crash")
		if done.Result != "after crash" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("provider calls = %d, want 2", calls)
		}
		steers, err = env.st.ListWorkerSteers(env.id)
		if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
			t.Fatalf("steer after recovery = %+v err=%v", steers, err)
		}
		appliedEvents := 0
		for _, typ := range env.eventTypes() {
			if typ == "worker.steer_applied" {
				appliedEvents++
			}
		}
		if appliedEvents != 1 {
			t.Fatalf("steer_applied events = %d, want 1", appliedEvents)
		}
	})
}

func TestRecoveryAfterRoundStartedResumesSameTurnWithoutIncrement(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if atomic.AddInt32(&calls, 1) == 1 {
			return toolResult("call-read", "read", map[string]any{"path": "data.txt"}, "tool_calls"), nil
		}
		return finalResult("done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "round started", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "data.txt"), []byte("data"), 0o600); err != nil {
		t.Fatal(err)
	}
	env.sup.testCrash = func(stage string) bool { return stage == "round_started" }
	env.start()
	waitRuntimeGone(t, env.sup)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls before round_started crash = %d, want 1", calls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Turn != 2 || rec.Status != "running" {
		t.Fatalf("durable after BeginNextRound = %+v err=%v", rec.Worker, err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || !wc.AwaitingModel || len(wc.ToolCalls) != 0 {
		t.Fatalf("durable round boundary context = %+v err=%v", wc, err)
	}
	recoverEnv(t, env, streamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after round resume")
	if done.Result != "done" || done.Turn != 2 || done.Error != "" {
		t.Fatalf("worker = %+v (turn must not increment twice)", done)
	}
	if atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("provider calls = %d, want 2", calls)
	}
}

func TestRecoveryQueuedStartsAndTerminalNeverRevive(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("queued done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "queued after restart", config.DefaultLimits())
	for _, tc := range []struct{ id, status string }{
		{"w-idle", "idle"}, {"w-failed", "failed"}, {"w-interrupted", "interrupted"},
		{"w-cancelled", "cancelled"}, {"w-dead", "dead"},
	} {
		addWorker(t, env, tc.id, tc.status, "terminal")
	}
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 0 {
		t.Fatalf("plan queued only = %+v err=%v", changed, err)
	}
	sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup
	if err := sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "queued worker idle after recovery")
	if done.Result != "queued done" || done.Turn != 1 {
		t.Fatalf("queued worker = %+v", done)
	}
	for _, tc := range []struct{ id, status string }{
		{"w-idle", "idle"}, {"w-failed", "failed"}, {"w-interrupted", "interrupted"},
		{"w-cancelled", "cancelled"}, {"w-dead", "dead"},
	} {
		rec, err := env.st.GetWorker(tc.id)
		if err != nil || rec.Status != tc.status {
			t.Fatalf("terminal worker %s changed: %+v err=%v", tc.id, rec.Worker, err)
		}
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1 (terminal workers never revive)", calls)
	}
}

func TestRecoveryMissingContextInterruptsWithoutSynthesis(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("should not run", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "unused", config.DefaultLimits())
	base, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	base.Status = "cancelled"
	if _, err := env.st.UpdateWorker(&base); err != nil {
		t.Fatal(err)
	}
	addWorker(t, env, "w-missing", "running", "missing context")
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" ||
		changed[0].Error != model.WorkerContextInconsistentError {
		t.Fatalf("missing context plan = %+v err=%v", changed, err)
	}
	if _, err := env.st.GetWorkerContext("w-missing"); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("missing context rows not cleaned: %v", err)
	}
	sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup
	if err := sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	time.Sleep(100 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatalf("provider called for missing context: %d", calls)
	}
	rec, err := env.st.GetWorker("w-missing")
	if err != nil || rec.Status != "interrupted" || rec.Error != model.WorkerContextInconsistentError {
		t.Fatalf("worker = %+v err=%v", rec.Worker, err)
	}
}

func TestRecoverySteerApplyOrderIsPreservedAtomically(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	var calls int32
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		mu.Lock()
		requests = append(requests, req)
		mu.Unlock()
		if n == 1 {
			return toolResult("call-read", "read", map[string]any{"path": "data.txt"}, "tool_calls"), nil
		}
		if n == 2 {
			close(started)
			<-release
			return finalResult("done", "stop"), nil
		}
		return finalResult("second", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "ordered steers", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "data.txt"), []byte("data"), 0o600); err != nil {
		t.Fatal(err)
	}
	env.start()
	// Wait until the worker is blocked in the second provider request so both
	// steers are accepted while that final response is in flight and applied
	// together at the final boundary.
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("second provider request did not start")
	}
	for _, msg := range []struct{ id, text string }{
		{"steer-a", "first"}, {"steer-b", "second"},
	} {
		if _, err := env.sup.Steer(context.Background(), env.id, msg.id, msg.text); err != nil {
			t.Fatalf("steer %s: %v", msg.id, err)
		}
	}
	close(release)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after ordered steers")
	if done.Result != "second" || done.Turn != 3 {
		t.Fatalf("worker = %+v", done)
	}
	steers, err := env.st.ListWorkerSteers(env.id)
	if err != nil || len(steers) != 2 || steers[0].Message != "first" || steers[1].Message != "second" {
		t.Fatalf("steers = %+v err=%v", steers, err)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 3 {
		t.Fatalf("provider calls = %d, want 3", calls)
	}
	msgs := requests[2].Messages
	firstIdx, secondIdx := -1, -1
	for i, m := range msgs {
		if m.Role == "user" && m.Content == "first" {
			firstIdx = i
		}
		if m.Role == "user" && m.Content == "second" {
			secondIdx = i
		}
	}
	if firstIdx < 0 || secondIdx < 0 || firstIdx >= secondIdx {
		t.Fatalf("steer message order = first %d second %d msgs=%+v", firstIdx, secondIdx, msgs)
	}
	applied := 0
	for _, typ := range env.eventTypes() {
		if typ == "worker.steer_applied" {
			applied++
		}
	}
	if applied != 2 {
		t.Fatalf("steer_applied events = %d, want 2", applied)
	}
}

func TestRecoveryDoesNotReviveAbortedWorker(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "abort queued before start", config.DefaultLimits())
	env.sup.beforeStartHook = func() { time.Sleep(100 * time.Millisecond) }
	env.start()
	if worker, err := env.sup.Abort(context.Background(), env.id); err != nil || worker.Status != "cancelled" {
		t.Fatalf("abort queued = %+v err=%v", worker, err)
	}
	time.Sleep(150 * time.Millisecond)
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 0 {
		t.Fatalf("plan aborted worker = %+v err=%v", changed, err)
	}
	sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup
	if err := sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	time.Sleep(100 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatalf("cancelled worker revived: calls=%d", calls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" {
		t.Fatalf("cancelled worker = %+v err=%v", rec.Worker, err)
	}
}
