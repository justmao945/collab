package agent

import (
	"context"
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
	"collab/node/internal/store"
)

func TestGracefulShutdownThenRecoveryResumesProviderAndQueued(t *testing.T) {
	started := make(chan struct{})
	var oldCalls int32
	oldStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&oldCalls, 1)
		close(started)
		<-ctx.Done()
		return provider.Result{}, ctx.Err()
	})
	env := newAgentEnv(t, oldStreamer, "graceful", config.DefaultLimits())
	addWorker(t, env, "q-after-restart", "queued", "queued brief")
	env.start()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("stream did not start")
	}
	env.sup.Shutdown()
	if atomic.LoadInt32(&oldCalls) != 1 {
		t.Fatalf("pre-shutdown provider calls = %d", oldCalls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "running" || rec.Turn != 1 || rec.Error != "" {
		t.Fatalf("running after graceful shutdown = %+v err=%v", rec.Worker, err)
	}
	qrec, err := env.st.GetWorker("q-after-restart")
	if err != nil || qrec.Status != "queued" {
		t.Fatalf("queued after graceful shutdown = %+v err=%v", qrec.Worker, err)
	}
	var newCalls int32
	var mu sync.Mutex
	var requests []provider.Request
	newStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&newCalls, 1)
		mu.Lock()
		requests = append(requests, req)
		mu.Unlock()
		return finalResult("recovered", "stop"), nil
	})
	changed := recoverEnv(t, env, newStreamer)
	if len(changed) != 1 || changed[0].ID != env.id || changed[0].Status != "running" || changed[0].CurrentActivity != "Resuming" {
		t.Fatalf("plan changed = %+v", changed)
	}
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "running worker idle")
	if done.Result != "recovered" || done.Turn != 1 {
		t.Fatalf("recovered running worker = %+v", done)
	}
	qdone := waitWorkerByID(t, env.st, "q-after-restart", func(w model.Worker) bool { return w.Status == "idle" }, "queued worker idle")
	if qdone.Result != "recovered" || qdone.Turn != 1 {
		t.Fatalf("recovered queued worker = %+v", qdone)
	}
	if atomic.LoadInt32(&newCalls) != 2 {
		t.Fatalf("recovery provider calls = %d, want 2", newCalls)
	}
	mu.Lock()
	defer mu.Unlock()
	for _, req := range requests {
		if req.SessionID == "session-worker-1" && len(req.Messages) != 2 {
			t.Fatalf("recovered running worker initial messages duplicated: %+v", req.Messages)
		}
	}
}

func TestGracefulShutdownDuringMutatingToolInterruptedOnRecovery(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return toolResult("call-bash", "bash", map[string]any{
			"command": "printf started > started.txt; sleep 5; printf x >> side.txt",
		}, "tool_calls"), nil
	})
	limits := config.DefaultLimits()
	limits.ToolTimeoutSeconds = 10
	limits.AbortGraceSeconds = 1
	env := newAgentEnv(t, streamer, "stopping tool", limits)
	env.start()
	waitWorkerByID(t, env.st, env.id, func(w model.Worker) bool {
		return w.CurrentActivity == "Running bash"
	}, "bash activity")
	deadline := time.Now().Add(3 * time.Second)
	startedPath := filepath.Join(env.root, "started.txt")
	for time.Now().Before(deadline) {
		if _, err := os.Stat(startedPath); err == nil {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if _, err := os.Stat(startedPath); err != nil {
		t.Fatalf("bash tool did not start: %v", err)
	}
	env.sup.Shutdown()
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "running" {
		t.Fatalf("worker after graceful shutdown during tool = %+v err=%v", rec.Worker, err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].ToolName != "bash" {
		t.Fatalf("tool ledger after shutdown = %+v err=%v", wc, err)
	}
	if _, err := os.Stat(filepath.Join(env.root, "side.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("side effect committed after canceled shutdown: %v", err)
	}
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" ||
		!strings.Contains(changed[0].Error, "bash") || !strings.Contains(changed[0].Error, "unknown side effects") {
		t.Fatalf("plan after shutdown tool = %+v err=%v", changed, err)
	}
	sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup
	if err := sup.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	time.Sleep(150 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1", calls)
	}
	if _, err := os.Stat(filepath.Join(env.root, "side.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("mutating bash replayed after recovery: %v", err)
	}
	if got := readFileString(t, startedPath); got != "started" {
		t.Fatalf("bash side effect changed after recovery: %q", got)
	}
}

func TestRecoveryPersistedCompactionAfterLengthResponse(t *testing.T) {
	var calls int32
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if len(req.Tools) == 0 {
			return provider.Result{Message: provider.Message{Role: "assistant"}}, nil
		}
		n := atomic.AddInt32(&calls, 1)
		mu.Lock()
		requests = append(requests, req)
		mu.Unlock()
		switch n {
		case 1:
			return toolResult("call-first", "read", map[string]any{"path": "large.txt"}, "tool_calls"), nil
		case 2:
			return toolResult("call-truncated", "write", map[string]any{"path": "truncated.txt", "content": "bad\n"}, "length"), nil
		default:
			return finalResult("recovered", "stop"), nil
		}
	})
	env := newAgentEnv(t, streamer, "compact and crash", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "large.txt"), []byte(strings.Repeat("context line\n", 2000)), 0o600); err != nil {
		t.Fatal(err)
	}
	env.sup.testCrash = func(stage string) bool { return stage == "context_compacted" }
	env.start()
	waitRuntimeGone(t, env.sup)
	if atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("provider calls before compaction crash = %d, want 2", calls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Turn != 2 || rec.Status != "running" {
		t.Fatalf("compaction worker state = %+v err=%v", rec.Worker, err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || !wc.AwaitingModel || len(wc.ToolCalls) != 0 {
		t.Fatalf("persisted compacted context = %+v err=%v", wc, err)
	}
	foundNote := false
	for _, m := range wc.Messages {
		if strings.HasPrefix(m.Content, compactionNote) {
			foundNote = true
		}
		if strings.Contains(m.Content, "truncated.txt") || strings.Contains(m.Content, "call-truncated") {
			t.Fatalf("truncated tool call persisted: %+v", wc.Messages)
		}
	}
	if !foundNote {
		t.Fatalf("compacted context not persisted: %+v", wc.Messages)
	}
	recoverEnv(t, env, streamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after compacted recovery")
	if done.Result != "recovered" || done.Turn != 2 || done.Error != "" {
		t.Fatalf("worker = %+v", done)
	}
	if atomic.LoadInt32(&calls) != 3 {
		t.Fatalf("provider calls = %d, want 3", calls)
	}
	if _, err := os.Stat(filepath.Join(env.root, "truncated.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("truncated tool call executed: %v", err)
	}
	mu.Lock()
	defer mu.Unlock()
	foundNote = false
	for _, m := range requests[2].Messages {
		if strings.HasPrefix(m.Content, compactionNote) {
			foundNote = true
		}
		if strings.Contains(m.Content, "truncated.txt") {
			t.Fatalf("truncated tool call leaked after recovery: %+v", requests[2].Messages)
		}
	}
	if !foundNote {
		t.Fatalf("recovered request missing persisted compaction: %+v", requests[2].Messages)
	}
}

func TestRecoveryContextHardCapFailsVisiblyAndCleansUp(t *testing.T) {
	var calls int32
	huge := strings.Repeat("x", model.MaxPersistedWorkerContextBytes+1024)
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult(huge, "stop"), nil
	})
	env := newAgentEnv(t, streamer, "too large", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed on context cap")
	if !strings.Contains(done.Error, "exceeds persisted size limit") || done.Result != "" {
		t.Fatalf("worker = %+v", done)
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1", calls)
	}
	if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("failed worker context not cleaned: %v", err)
	}
}
