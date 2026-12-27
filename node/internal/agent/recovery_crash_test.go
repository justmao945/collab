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

func TestRecoveryFreshStartCommitReplaysSameTurnWithoutLazyInit(t *testing.T) {
	for _, stage := range []string{"start_committed", "before_provider_request"} {
		t.Run(stage, func(t *testing.T) {
			var calls int32
			var mu sync.Mutex
			var requests []provider.Request
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				atomic.AddInt32(&calls, 1)
				mu.Lock()
				requests = append(requests, req)
				mu.Unlock()
				return finalResult("done", "stop"), nil
			})
			env := newAgentEnv(t, streamer, "fresh brief", config.DefaultLimits())
			env.sup.testCrash = func(got string) bool { return got == stage }
			env.start()
			waitRuntimeGone(t, env.sup)
			if atomic.LoadInt32(&calls) != 0 {
				t.Fatalf("provider called before crash checkpoint %s: %d", stage, calls)
			}
			rec, err := env.st.GetWorker(env.id)
			if err != nil || rec.Status != "running" || rec.Turn != 1 || rec.CurrentActivity != "Thinking" {
				t.Fatalf("durable start state = %+v err=%v", rec.Worker, err)
			}
			wc, err := env.st.GetWorkerContext(env.id)
			if err != nil || !wc.AwaitingModel || len(wc.Messages) != 2 || len(wc.ToolCalls) != 0 {
				t.Fatalf("durable initial context = %+v err=%v", wc, err)
			}
			if wc.Messages[0].Role != "system" || !strings.Contains(wc.Messages[0].Content, "Be exact.") ||
				wc.Messages[1].Role != "user" || wc.Messages[1].Content != "fresh brief" {
				t.Fatalf("initial messages = %+v", wc.Messages)
			}
			changed := recoverEnv(t, env, streamer)
			if len(changed) != 1 || changed[0].Status != "running" || changed[0].CurrentActivity != "Resuming" {
				t.Fatalf("plan changed = %+v", changed)
			}
			done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after recovery")
			if done.Result != "done" || done.Turn != 1 || done.Error != "" {
				t.Fatalf("recovered worker = %+v", done)
			}
			if atomic.LoadInt32(&calls) != 1 {
				t.Fatalf("provider calls = %d, want 1", calls)
			}
			mu.Lock()
			defer mu.Unlock()
			if len(requests) != 1 || len(requests[0].Messages) != 2 {
				t.Fatalf("requests = %+v", requests)
			}
			if requests[0].Messages[0].Role != "system" || requests[0].Messages[1].Content != "fresh brief" {
				t.Fatalf("recovered request messages = %+v", requests[0].Messages)
			}
			if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
				t.Fatalf("terminal context not cleaned: %v", err)
			}
		})
	}
}

func TestRecoveryBeforeAssistantCommitReplaysProviderWithoutDuplicateTool(t *testing.T) {
	var calls int32
	var crashed int32
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		mu.Lock()
		requests = append(requests, req)
		mu.Unlock()
		if n <= 2 {
			return toolResult("call-1", "bash", map[string]any{"command": "printf x >> counter.txt"}, "tool_calls"), nil
		}
		return finalResult("done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "run once", config.DefaultLimits())
	env.sup.testCrash = func(stage string) bool {
		return stage == "before_assistant_commit" && atomic.CompareAndSwapInt32(&crashed, 0, 1)
	}
	env.start()
	waitRuntimeGone(t, env.sup)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls before crash = %d, want 1", calls)
	}
	if _, err := os.Stat(filepath.Join(env.root, "counter.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("tool ran before assistant commit crash: %v", err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || !wc.AwaitingModel || len(wc.Messages) != 2 || len(wc.ToolCalls) != 0 {
		t.Fatalf("durable pre-commit context = %+v err=%v", wc, err)
	}
	recoverEnv(t, env, streamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after replay")
	if done.Result != "done" || done.Turn != 2 || done.Error != "" {
		t.Fatalf("final worker = %+v", done)
	}
	if atomic.LoadInt32(&calls) != 3 {
		t.Fatalf("provider calls = %d, want 3 (one discarded replay plus final)", calls)
	}
	if got := readFileString(t, filepath.Join(env.root, "counter.txt")); got != "x" {
		t.Fatalf("tool side effect = %q, want exactly one x", got)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 3 {
		t.Fatalf("requests = %d", len(requests))
	}
	if len(requests[1].Messages) != 2 || len(requests[2].Messages) != 4 {
		t.Fatalf("provider replay/context message counts = %d/%d", len(requests[1].Messages), len(requests[2].Messages))
	}
}

func TestRecoveryAfterAssistantCommitPendingAndPartialToolBatch(t *testing.T) {
	t.Run("assistant_committed pending tool executes once", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return toolResult("call-a", "bash", map[string]any{"command": "printf a >> log.txt"}, "tool_calls"), nil
			}
			return finalResult("done", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "pending tool", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "assistant_committed" }
		env.start()
		waitRuntimeGone(t, env.sup)
		if _, err := os.Stat(filepath.Join(env.root, "log.txt")); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("pending tool executed before crash: %v", err)
		}
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || wc.AwaitingModel || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallPending {
			t.Fatalf("durable pending ledger = %+v err=%v", wc, err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
		if done.Result != "done" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "a" {
			t.Fatalf("side effect = %q", got)
		}
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("provider calls = %d", calls)
		}
	})

	t.Run("partial batch reuses done result and runs pending once", func(t *testing.T) {
		var calls int32
		var crashed int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				res := finalResult("", "tool_calls")
				res.Message = provider.Message{Role: "assistant", ToolCalls: []provider.ToolCall{
					{ID: "call-a", Type: "function", Function: provider.ToolCallFunction{Name: "bash", Arguments: `{"command":"printf a >> log.txt"}`}},
					{ID: "call-b", Type: "function", Function: provider.ToolCallFunction{Name: "bash", Arguments: `{"command":"printf b >> log.txt"}`}},
				}}
				return res, nil
			}
			return finalResult("done", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "partial batch", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool {
			return stage == "tool_committed" && atomic.CompareAndSwapInt32(&crashed, 0, 1)
		}
		env.start()
		waitRuntimeGone(t, env.sup)
		if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "a" {
			t.Fatalf("after first tool = %q", got)
		}
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.ToolCalls) != 2 || wc.ToolCalls[0].State != model.ToolCallDone || wc.ToolCalls[1].State != model.ToolCallPending {
			t.Fatalf("partial ledger = %+v err=%v", wc, err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
		if done.Result != "done" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "ab" {
			t.Fatalf("side effects = %q, want ab without replaying done call", got)
		}
	})

	t.Run("before_tool_start pending tool executes once", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return toolResult("call-w", "write", map[string]any{"path": "pending.txt", "content": "x"}, "tool_calls"), nil
			}
			return finalResult("done", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "before tool start", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "before_tool_start" }
		env.start()
		waitRuntimeGone(t, env.sup)
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallPending {
			t.Fatalf("before-start ledger = %+v err=%v", wc, err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
		if done.Result != "done" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if got := readFileString(t, filepath.Join(env.root, "pending.txt")); got != "x" {
			t.Fatalf("pending write content = %q", got)
		}
	})

	t.Run("before_boundary reuses done tool without replay", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return toolResult("call-a", "bash", map[string]any{"command": "printf a >> log.txt"}, "tool_calls"), nil
			}
			return finalResult("done", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "before boundary", config.DefaultLimits())
		env.sup.testCrash = func(stage string) bool { return stage == "before_boundary" }
		env.start()
		waitRuntimeGone(t, env.sup)
		if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "a" {
			t.Fatalf("after tool = %q", got)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle")
		if done.Result != "done" || done.Turn != 2 {
			t.Fatalf("worker = %+v", done)
		}
		if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "a" {
			t.Fatalf("done tool replayed: %q", got)
		}
	})
}

func TestRecoveryMutatingRunningInterruptedNeverReplays(t *testing.T) {
	cases := []struct {
		name      string
		tool      string
		args      map[string]any
		prepare   func(t *testing.T, root string)
		reset     func(t *testing.T, root string)
		assertNot string
	}{
		{
			name: "write", tool: "write", args: map[string]any{"path": "created.txt", "content": "x"},
			reset: func(t *testing.T, root string) {
				if err := os.Remove(filepath.Join(root, "created.txt")); err != nil && !errors.Is(err, os.ErrNotExist) {
					t.Fatal(err)
				}
			},
			assertNot: "created.txt",
		},
		{
			name: "edit", tool: "edit",
			args: map[string]any{"path": "target.txt", "old_string": "old", "new_string": "new"},
			prepare: func(t *testing.T, root string) {
				if err := os.WriteFile(filepath.Join(root, "target.txt"), []byte("old"), 0o600); err != nil {
					t.Fatal(err)
				}
			},
			reset: func(t *testing.T, root string) {
				if err := os.WriteFile(filepath.Join(root, "target.txt"), []byte("old"), 0o600); err != nil {
					t.Fatal(err)
				}
			},
			assertNot: "new",
		},
		{
			name: "bash", tool: "bash", args: map[string]any{"command": "printf x >> counter.txt"},
			reset: func(t *testing.T, root string) {
				if err := os.Remove(filepath.Join(root, "counter.txt")); err != nil && !errors.Is(err, os.ErrNotExist) {
					t.Fatal(err)
				}
			},
			assertNot: "counter.txt",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var calls int32
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				atomic.AddInt32(&calls, 1)
				return toolResult("call-1", tc.tool, tc.args, "tool_calls"), nil
			})
			env := newAgentEnv(t, streamer, "mutate once", config.DefaultLimits())
			if tc.prepare != nil {
				tc.prepare(t, env.root)
			}
			env.sup.testCrash = func(stage string) bool { return stage == "before_tool_commit" }
			env.start()
			waitRuntimeGone(t, env.sup)
			wc, err := env.st.GetWorkerContext(env.id)
			if err != nil || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].ToolName != tc.tool {
				t.Fatalf("running ledger = %+v err=%v", wc, err)
			}
			tc.reset(t, env.root)
			changed, err := env.st.PlanWorkerRecovery(time.Now())
			if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" {
				t.Fatalf("planned interrupted = %+v err=%v", changed, err)
			}
			if !strings.Contains(changed[0].Error, tc.tool) || !strings.Contains(changed[0].Error, "unknown side effects") {
				t.Fatalf("unknown side-effect error = %q", changed[0].Error)
			}
			if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
				t.Fatalf("terminal context not cleaned: %v", err)
			}
			sup := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
			env.sup = sup
			if err := sup.Recover(); err != nil {
				t.Fatalf("Recover terminal worker: %v", err)
			}
			time.Sleep(100 * time.Millisecond)
			rec, err := env.st.GetWorker(env.id)
			if err != nil || rec.Status != "interrupted" || rec.Turn != 1 {
				t.Fatalf("terminal worker after recover = %+v err=%v", rec.Worker, err)
			}
			if atomic.LoadInt32(&calls) != 1 {
				t.Fatalf("provider calls after terminal recovery = %d, want 1", calls)
			}
			changed, err = env.st.PlanWorkerRecovery(time.Now())
			if err != nil || len(changed) != 0 {
				t.Fatalf("second plan = %+v err=%v", changed, err)
			}
			switch tc.name {
			case "edit":
				if got := readFileString(t, filepath.Join(env.root, "target.txt")); got != "old" {
					t.Fatalf("edit replayed: file = %q", got)
				}
			default:
				if _, err := os.Stat(filepath.Join(env.root, tc.assertNot)); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("mutating tool replayed and recreated %s: %v", tc.assertNot, err)
				}
			}
		})
	}
}

func TestRecoveryReadOnlyRunningRetriesSafely(t *testing.T) {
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
		return finalResult("done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "read retry", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "data.txt"), []byte("hello"), 0o600); err != nil {
		t.Fatal(err)
	}
	env.sup.testCrash = func(stage string) bool { return stage == "before_tool_commit" }
	env.start()
	waitRuntimeGone(t, env.sup)
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || wc.AwaitingModel || len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].ToolName != "read" {
		t.Fatalf("read-only running ledger = %+v err=%v", wc, err)
	}
	changed := recoverEnv(t, env, streamer)
	if len(changed) != 1 || changed[0].Status != "running" || changed[0].CurrentActivity != "Resuming" {
		t.Fatalf("plan read-only recovery = %+v", changed)
	}
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after read retry")
	if done.Result != "done" || done.Turn != 2 || done.Error != "" {
		t.Fatalf("worker = %+v", done)
	}
	if atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("provider calls = %d, want 2 (tool batch was not re-requested)", calls)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 2 {
		t.Fatalf("requests = %d", len(requests))
	}
	toolMessages := 0
	for _, m := range requests[1].Messages {
		if m.Role == "tool" && m.ToolCallID == "call-read" {
			toolMessages++
			if !strings.Contains(m.Content, "hello") {
				t.Fatalf("read result = %q", m.Content)
			}
		}
	}
	if toolMessages != 1 {
		t.Fatalf("tool result messages = %d, want 1: %+v", toolMessages, requests[1].Messages)
	}
}
