package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

type streamFunc func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error)

func (f streamFunc) Stream(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
	return f(ctx, req, onOutput)
}

func finalResult(text, finish string) provider.Result {
	return provider.Result{
		Message:      provider.Message{Role: "assistant", Content: text, ReasoningContent: "test reasoning"},
		Usage:        provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10},
		FinishReason: finish,
	}
}

func toolResult(id, name string, args any, finish string) provider.Result {
	raw, _ := json.Marshal(args)
	return provider.Result{
		Message: provider.Message{Role: "assistant", ToolCalls: []provider.ToolCall{{
			ID: id, Type: "function", Function: provider.ToolCallFunction{Name: name, Arguments: string(raw)},
		}}},
		Usage:        provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10},
		FinishReason: finish,
	}
}

type agentEnv struct {
	t        *testing.T
	st       *store.Store
	sup      *Supervisor
	root     string
	settings config.Settings
	id       string
	mu       sync.Mutex
	events   []model.Event
}

func newAgentEnv(t *testing.T, streamer provider.Streamer, brief string, limits config.LimitsConfig) *agentEnv {
	t.Helper()
	base := t.TempDir()
	root := filepath.Join(base, "project")
	if err := os.MkdirAll(root, 0o755); err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{Name: "agent test", PublicOrigin: "http://192.168.1.20:7443", Limits: limits}
	settings.Limits.EventRetention = 1000
	settings.Limits.LogRetention = 100
	st, err := store.Open(base, settings.Limits.EventRetention, settings.Limits.LogRetention, 100, 100)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	if err := st.CreateSettings(&settings); err != nil {
		t.Fatal(err)
	}
	project := config.ProjectConfig{ID: "proj", Name: "Project", Root: root, MaxWorkers: 4, Revision: 1}
	if err := st.CreateProject(&project); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "worker-1", ProjectID: "proj", ProfileID: "profile", ProfileRevision: 1,
			Name: "Worker", ModelAlias: "ds", ModelName: "DeepSeek", Effort: "high",
			Brief: brief, Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProfilePrompt: "Be exact.", SessionID: "session-1", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
	env := &agentEnv{t: t, st: st, root: root, settings: settings, id: rec.ID}
	st.SetEventSink(func(ev model.Event) {
		env.mu.Lock()
		env.events = append(env.events, ev)
		env.mu.Unlock()
	})
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	env.sup = NewSupervisor(st, streamer, func() config.Settings { return settings }, nil)
	t.Cleanup(func() {
		env.sup.Shutdown()
		_ = st.Close()
	})
	return env
}

func (e *agentEnv) start() { e.sup.Start(e.id) }

func (e *agentEnv) wait(pred func(model.Worker) bool, what string) model.Worker {
	e.t.Helper()
	deadline := time.Now().Add(8 * time.Second)
	var last model.Worker
	for time.Now().Before(deadline) {
		rec, err := e.st.GetWorker(e.id)
		if err != nil {
			e.t.Fatal(err)
		}
		last = rec.Worker
		if pred(last) {
			return last
		}
		time.Sleep(10 * time.Millisecond)
	}
	e.t.Fatalf("timed out waiting for %s; last=%+v", what, last)
	return last
}

func (e *agentEnv) eventTypes() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]string, 0, len(e.events))
	for _, ev := range e.events {
		out = append(out, ev.Type)
	}
	return out
}

func TestSteerWaitsForActiveToolAndAppliesAtBoundary(t *testing.T) {
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		mu.Lock()
		requests = append(requests, req)
		call := len(requests)
		mu.Unlock()
		if call == 1 {
			return toolResult("call-bash", "bash", map[string]any{"command": "sleep 0.3; echo tool-finished"}, "tool_calls"), nil
		}
		return finalResult("after steer", "stop"), nil
	})
	limits := config.DefaultLimits()
	limits.ToolTimeoutSeconds = 5
	limits.AbortGraceSeconds = 1
	env := newAgentEnv(t, streamer, "run a tool", limits)
	env.start()
	env.wait(func(w model.Worker) bool {
		return w.Status == "running" && w.CurrentActivity == "Running bash"
	}, "running bash tool")
	worker, err := env.sup.Steer(context.Background(), env.id, "steer-1", "change plan")
	if err != nil || worker.ID != env.id {
		t.Fatalf("steer = %+v err=%v", worker, err)
	}
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after steer")
	if done.Result != "after steer" || done.Turn != 2 || done.Error != "" {
		t.Fatalf("final worker = %+v", done)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 2 {
		t.Fatalf("requests = %d", len(requests))
	}
	msgs := requests[1].Messages
	lastTool, lastUser := -1, -1
	for i, m := range msgs {
		if m.Role == "tool" && m.ToolCallID == "call-bash" {
			lastTool = i
			if !strings.Contains(m.Content, "tool-finished") {
				t.Fatalf("tool result did not complete before steer boundary: %q", m.Content)
			}
		}
		if m.Role == "user" && m.Content == "change plan" {
			lastUser = i
		}
	}
	if lastTool < 0 || lastUser < 0 || lastTool >= lastUser {
		t.Fatalf("tool result must precede injected steer: tool=%d user=%d msgs=%+v", lastTool, lastUser, msgs)
	}
	steers, err := env.st.ListWorkerSteers(env.id)
	if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
		t.Fatalf("steers = %+v err=%v", steers, err)
	}
	types := env.eventTypes()
	accepted, applied := -1, -1
	for i, typ := range types {
		if typ == "worker.steer_accepted" && accepted < 0 {
			accepted = i
		}
		if typ == "worker.steer_applied" && applied < 0 {
			applied = i
		}
	}
	if accepted < 0 || applied < 0 || accepted >= applied {
		t.Fatalf("steer events = %v", types)
	}
}

func TestSteerDuringFinalResponseStartsAnotherRound(t *testing.T) {
	streamStarted := make(chan struct{})
	release := make(chan struct{})
	var call int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&call, 1)
		if n == 1 {
			close(streamStarted)
			<-release
			return finalResult("initial final", "stop"), nil
		}
		return finalResult("after final steer", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "brief", config.DefaultLimits())
	env.start()
	select {
	case <-streamStarted:
	case <-time.After(5 * time.Second):
		t.Fatal("model stream did not start")
	}
	env.wait(func(w model.Worker) bool { return w.Status == "running" }, "running")
	if _, err := env.sup.Steer(context.Background(), env.id, "late-steer", "late instruction"); err != nil {
		t.Fatalf("steer during final response: %v", err)
	}
	close(release)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after final-boundary steer")
	if done.Result != "after final steer" || done.Turn != 2 {
		t.Fatalf("final worker = %+v", done)
	}
	if atomic.LoadInt32(&call) != 2 {
		t.Fatalf("stream calls = %d", call)
	}
}

func TestAbortCancelsStreamAndDiscardsPendingSteers(t *testing.T) {
	started := make(chan struct{})
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		close(started)
		<-ctx.Done()
		return provider.Result{}, ctx.Err()
	})
	env := newAgentEnv(t, streamer, "blocking stream", config.DefaultLimits())
	env.start()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("stream not started")
	}
	env.wait(func(w model.Worker) bool { return w.Status == "running" }, "running")
	if _, err := env.sup.Steer(context.Background(), env.id, "steer-before-abort", "queued"); err != nil {
		t.Fatalf("steer before abort: %v", err)
	}
	worker, err := env.sup.Abort(context.Background(), env.id)
	if err != nil || worker.Status != "cancelled" || worker.Result != "" || worker.Error != "" || worker.CurrentActivity != "" {
		t.Fatalf("abort = %+v err=%v", worker, err)
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("stream calls after abort = %d", calls)
	}
	steers, err := env.st.ListWorkerSteers(env.id)
	if err != nil || len(steers) != 1 || steers[0].AppliedAt != "" {
		t.Fatalf("pending steer should stay unapplied: %+v err=%v", steers, err)
	}
	if _, err := env.sup.Steer(context.Background(), env.id, "after-abort", "nope"); !errors.Is(err, ErrNotRunning) {
		t.Fatalf("steer after abort err = %v", err)
	}
	types := env.eventTypes()
	for _, typ := range types {
		if typ == "worker.steer_applied" {
			t.Fatalf("aborted steer was marked applied: %v", types)
		}
	}
}

func TestAbortKillsActiveBashTool(t *testing.T) {
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		return toolResult("call-sleep", "bash", map[string]any{"command": "echo $$ > pid; sleep 30"}, "tool_calls"), nil
	})
	limits := config.DefaultLimits()
	limits.ToolTimeoutSeconds = 30
	limits.AbortGraceSeconds = 1
	env := newAgentEnv(t, streamer, "start shell", limits)
	env.start()
	env.wait(func(w model.Worker) bool { return w.CurrentActivity == "Running bash" }, "bash activity")
	pidPath := filepath.Join(env.root, "pid")
	var pid int
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		raw, err := os.ReadFile(pidPath)
		if err == nil {
			_, _ = fmt.Sscanf(strings.TrimSpace(string(raw)), "%d", &pid)
			if pid > 0 {
				break
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	if pid <= 0 {
		t.Fatal("shell did not write pid")
	}
	worker, err := env.sup.Abort(context.Background(), env.id)
	if err != nil || worker.Status != "cancelled" {
		t.Fatalf("abort = %+v err=%v", worker, err)
	}
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if errors.Is(syscall.Kill(pid, 0), syscall.ESRCH) {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("bash process %d still alive after Worker abort", pid)
}

func TestLengthResponseCompactsWithoutExecutingTruncatedToolCall(t *testing.T) {
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		mu.Lock()
		requests = append(requests, req)
		call := len(requests)
		mu.Unlock()
		switch call {
		case 1:
			return toolResult("call-first", "read", map[string]any{"path": "large.txt"}, "tool_calls"), nil
		case 2:
			// Truncated response with a plausible tool call: it must never run.
			return toolResult("call-truncated", "write", map[string]any{"path": "truncated.txt", "content": "bad\n"}, "length"), nil
		default:
			return finalResult("recovered", "stop"), nil
		}
	})
	env := newAgentEnv(t, streamer, "read large then recover", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "large.txt"), []byte(strings.Repeat("context line\n", 2000)), 0o600); err != nil {
		t.Fatal(err)
	}
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after recovery")
	if done.Result != "recovered" || done.Error != "" {
		t.Fatalf("worker = %+v", done)
	}
	if _, err := os.Stat(filepath.Join(env.root, "truncated.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("truncated tool call executed: %v", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 3 {
		t.Fatalf("requests = %d", len(requests))
	}
	foundCompaction := false
	for _, m := range requests[2].Messages {
		if strings.HasPrefix(m.Content, compactionNote) {
			foundCompaction = true
		}
		if strings.Contains(m.Content, "truncated.txt") {
			t.Fatalf("truncated assistant leaked into retry context: %+v", requests[2].Messages)
		}
	}
	if !foundCompaction {
		t.Fatalf("retry context was not compacted: %+v", requests[2].Messages)
	}
}

func TestContextOverflowRetriesOnceThenFailsVisibly(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			return toolResult("call-read", "read", map[string]any{"path": "large.txt"}, "tool_calls"), nil
		}
		return provider.Result{}, errors.New("maximum context length exceeded")
	})
	env := newAgentEnv(t, streamer, "read large", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "large.txt"), []byte(strings.Repeat("context line\n", 2000)), 0o600); err != nil {
		t.Fatal(err)
	}
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed after repeated overflow")
	if !strings.Contains(done.Error, "maximum context length") || done.Result != "" {
		t.Fatalf("worker = %+v", done)
	}
	// Initial tool round, overflow, one recovery retry that also overflows.
	if atomic.LoadInt32(&calls) != 3 {
		t.Fatalf("requests = %d, want 3 (no infinite retry)", calls)
	}
}

func TestShutdownPreservesResumableWorkerWithoutImmediateReplay(t *testing.T) {
	started := make(chan struct{})
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		close(started)
		<-ctx.Done()
		return provider.Result{}, ctx.Err()
	})
	env := newAgentEnv(t, streamer, "long work", config.DefaultLimits())
	env.start()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("stream did not start")
	}
	env.sup.Shutdown()
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "running" || rec.Error != "" || rec.Result != "" || rec.Turn != 1 {
		t.Fatalf("shutdown worker = %+v err=%v", rec.Worker, err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || !wc.AwaitingModel || len(wc.Messages) != 2 || len(wc.ToolCalls) != 0 {
		t.Fatalf("shutdown context = %+v err=%v", wc, err)
	}
	time.Sleep(50 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("shutdown replayed model request: calls=%d", calls)
	}
	// A fresh Supervisor alone does not auto-recover; startup must Plan+Recover.
	env.sup = NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	time.Sleep(50 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("new supervisor auto-replayed unrecovered worker: calls=%d", calls)
	}
}

func TestAbortQueuedWorkerBeforeStart(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("should not run", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "queued", config.DefaultLimits())
	worker, err := env.sup.Abort(context.Background(), env.id)
	if err != nil || worker.Status != "cancelled" || worker.Result != "" || worker.Error != "" {
		t.Fatalf("queued abort = %+v err=%v", worker, err)
	}
	env.start()
	time.Sleep(50 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 0 {
		t.Fatalf("cancelled worker started model calls: %d", calls)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" {
		t.Fatalf("worker after attempted start = %+v err=%v", rec.Worker, err)
	}
}

func TestProjectRootIsCapturedAtStart(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n == 1 {
			close(started)
			<-release
			return toolResult("call-write", "write", map[string]any{"path": "captured.txt", "content": "ok\n"}, "tool_calls"), nil
		}
		return finalResult("root captured", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "write in captured root", config.DefaultLimits())
	env.start()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("stream did not start")
	}
	newRoot := filepath.Join(t.TempDir(), "moved-project")
	if err := os.MkdirAll(newRoot, 0o755); err != nil {
		t.Fatal(err)
	}
	project, err := env.st.GetProject("proj")
	if err != nil {
		t.Fatal(err)
	}
	project.Root = newRoot
	if err := env.st.UpdateProject(&project); err != nil {
		t.Fatalf("update project root while worker active: %v", err)
	}
	close(release)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after root update")
	if done.Result != "root captured" {
		t.Fatalf("worker = %+v", done)
	}
	if _, err := os.Stat(filepath.Join(env.root, "captured.txt")); err != nil {
		t.Fatalf("file not written to originally captured root: %v", err)
	}
	if _, err := os.Stat(filepath.Join(newRoot, "captured.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("active worker followed edited project root: %v", err)
	}
}

func TestNoFixedRoundCapAndTurnsCountModelRequests(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		if n <= 4 {
			return toolResult(fmt.Sprintf("call-%d", n), "read", map[string]any{"path": "missing.txt"}, "tool_calls"), nil
		}
		return finalResult("done after five rounds", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "multiple rounds", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after five rounds")
	if done.Result != "done after five rounds" || done.Turn != 5 || atomic.LoadInt32(&calls) != 5 {
		t.Fatalf("worker=%+v calls=%d", done, calls)
	}
}

func (e *agentEnv) waitRuntimeGone() {
	e.t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		e.sup.mu.Lock()
		_, active := e.sup.workers[e.id]
		e.sup.mu.Unlock()
		if !active {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	e.t.Fatal("worker runtime goroutine did not exit")
}

func (e *agentEnv) hasWorkerEventWithStatus(status string) bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, ev := range e.events {
		if ev.Type != "worker.updated" {
			continue
		}
		var worker model.Worker
		if err := json.Unmarshal(ev.Data, &worker); err == nil && worker.Status == status {
			return true
		}
	}
	return false
}

func TestQueuedAbortAfterRegistrationBeforeRunNeverStarts(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return finalResult("must not run", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "queued race", config.DefaultLimits())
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
	worker, err := env.sup.Abort(context.Background(), env.id)
	if err != nil || worker.Status != "cancelled" || worker.Result != "" || worker.Error != "" {
		t.Fatalf("queued abort at barrier = %+v err=%v", worker, err)
	}
	close(release)
	env.waitRuntimeGone()
	env.sup.Shutdown()
	if got := atomic.LoadInt32(&calls); got != 0 {
		t.Fatalf("aborted queued runtime called provider %d times", got)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" || rec.Turn != 0 || rec.CurrentActivity != "" {
		t.Fatalf("worker after aborted start race = %+v err=%v", rec.Worker, err)
	}
	if env.hasWorkerEventWithStatus("running") {
		t.Fatal("aborted queued worker emitted a running update")
	}
}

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
	if err != nil || !applied || worker.Status != "cancelled" {
		t.Fatalf("conditional queued cancellation = %+v applied=%v err=%v", worker, applied, err)
	}
	close(release)
	env.waitRuntimeGone()
	env.sup.Shutdown()
	if got := atomic.LoadInt32(&calls); got != 0 {
		t.Fatalf("stale runtime called provider %d times after durable cancellation", got)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" || rec.Turn != 0 || rec.CurrentActivity != "" {
		t.Fatalf("worker after stale runtime exit = %+v err=%v", rec.Worker, err)
	}
	if env.hasWorkerEventWithStatus("running") {
		t.Fatal("stale runtime emitted a running update after durable cancellation")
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
	if done.Usage.Input != 250 || done.Usage.Output != 40 || done.Usage.Cache != 50 ||
		done.Usage.Requests != 2 || done.Usage.CacheRate != 20 {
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
	if stored.UsageState.Requests != 2 || stored.UsageState.GenerationMs != 1500 ||
		stored.UsageState.MeasuredTokens != 40 || stored.ContextWindow != 1_000_000 {
		t.Fatalf("persisted usage state = %+v", stored.UsageState)
	}
	env.mu.Lock()
	events := append([]model.Event(nil), env.events...)
	env.mu.Unlock()
	var sawUsageUpdate bool
	for _, ev := range events {
		if ev.Type != "worker.updated" {
			continue
		}
		var worker model.Worker
		if err := json.Unmarshal(ev.Data, &worker); err != nil {
			t.Fatal(err)
		}
		if worker.Usage.Requests == 2 && worker.ContextWindow == 1_000_000 {
			sawUsageUpdate = true
		}
	}
	if !sawUsageUpdate {
		t.Fatal("no worker.updated event carried the final usage snapshot")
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
	if done.Usage.Requests != 0 || done.Usage.Input != 0 || done.Usage.Output != 0 ||
		done.Usage.Cache != 0 || done.Usage.Context != nil || done.Usage.OutputRate != nil {
		t.Fatalf("usage should stay unavailable: %+v", done.Usage)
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
	if done.Usage.Requests != 2 || done.Usage.Input != 180 || done.Usage.Output != 20 {
		t.Fatalf("totals = %+v", done.Usage)
	}
	if done.Usage.Context == nil || *done.Usage.Context != 100 {
		t.Fatalf("context = %v, want 100", done.Usage.Context)
	}
	if done.Usage.OutputRate == nil || *done.Usage.OutputRate != 20 {
		t.Fatalf("outputRate = %v, want only the measurable round's 10/0.5s = 20", done.Usage.OutputRate)
	}
}
