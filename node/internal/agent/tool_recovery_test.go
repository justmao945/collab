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
	"collab/node/internal/tools"
)

func TestRecoveryWithSomeDoneReadsAndCheckpointReplay(t *testing.T) {
	t.Run("done read segment reused while barrier edit reruns pending", func(t *testing.T) {
		env := newAgentEnv(t, nil, "recover reads", config.DefaultLimits())
		for name, content := range map[string]string{
			"a.txt": "A\n", "b.txt": "B\n", "c.txt": "old\n", "d.txt": "D\n",
		} {
			if err := os.WriteFile(filepath.Join(env.root, name), []byte(content), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		var calls int32
		var reqMu sync.Mutex
		var requests []provider.Request
		var crashed int32
		env.sup.streamer = streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			reqMu.Lock()
			requests = append(requests, req)
			reqMu.Unlock()
			if atomic.AddInt32(&calls, 1) == 1 {
				return batchToolResult(
					toolCall("call-r1", "read", map[string]any{"path": "a.txt"}),
					toolCall("call-r2", "read", map[string]any{"path": "b.txt"}),
					toolCall("call-e", "edit", map[string]any{"path": "c.txt", "old_string": "old\n", "new_string": "new\n"}),
					toolCall("call-r3", "read", map[string]any{"path": "c.txt"}),
					toolCall("call-r4", "read", map[string]any{"path": "d.txt"}),
				), nil
			}
			return finalResult("done", "stop"), nil
		})
		env.sup.testCrash = func(stage string) bool {
			return stage == "tool_committed" && atomic.CompareAndSwapInt32(&crashed, 0, 1)
		}
		env.start()
		waitRuntimeGone(t, env.sup)
		if got := readFileString(t, filepath.Join(env.root, "c.txt")); got != "old\n" {
			t.Fatalf("edit executed before crash checkpoint: %q", got)
		}
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.ToolCalls) != 5 {
			t.Fatalf("post-crash context = %+v err=%v", wc, err)
		}
		for i := 0; i < 2; i++ {
			if wc.ToolCalls[i].State != model.ToolCallDone || wc.ToolCalls[i].ResultOrdinal < 0 {
				t.Fatalf("read %d not durably done: %+v", i, wc.ToolCalls[i])
			}
		}
		for i := 2; i < 5; i++ {
			if wc.ToolCalls[i].State != model.ToolCallPending {
				t.Fatalf("row %d state = %s, want pending", i, wc.ToolCalls[i].State)
			}
		}
		if len(wc.Messages) != 5 {
			t.Fatalf("post-crash messages = %d, want assistant + two done read results", len(wc.Messages))
		}
		// If the durable done reads were replayed, they would observe these changes.
		if err := os.WriteFile(filepath.Join(env.root, "a.txt"), []byte("CHANGED-A\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(env.root, "b.txt"), []byte("CHANGED-B\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		recoverEnv(t, env, env.sup.streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after recovery")
		if done.Result != "done" || done.Turn != 2 || done.Error != "" || atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("worker = %+v calls=%d", done, calls)
		}
		if got := readFileString(t, filepath.Join(env.root, "c.txt")); got != "new\n" {
			t.Fatalf("pending edit did not run on recovery: %q", got)
		}
		reqMu.Lock()
		finalMessages := append([]provider.Message(nil), requests[1].Messages...)
		reqMu.Unlock()
		toolMsgs := toolMessages(t, finalMessages)
		wantOrder := []string{"call-r1", "call-r2", "call-e", "call-r3", "call-r4"}
		if len(toolMsgs) != len(wantOrder) {
			t.Fatalf("tool messages = %d, want %d: %+v", len(toolMsgs), len(wantOrder), toolMsgs)
		}
		for i, id := range wantOrder {
			if toolMsgs[i].ToolCallID != id {
				t.Fatalf("tool order[%d] = %q, want %q", i, toolMsgs[i].ToolCallID, id)
			}
		}
		for i, want := range []string{"A\n", "B\n", "new\n", "D\n"} {
			idx := []int{0, 1, 3, 4}[i]
			body := toolResultBody(t, toolMsgs[idx])
			if body["ok"] != true || body["content"] != want {
				t.Fatalf("recovered read %s = %v, want %q", wantOrder[idx], body, want)
			}
		}
		if body := toolResultBody(t, toolMsgs[2]); body["ok"] != true || body["changed"] != true {
			t.Fatalf("edit result = %v", body)
		}
	})

	t.Run("crash before read segment checkpoint replays only reads", func(t *testing.T) {
		env := newAgentEnv(t, nil, "crash read segment", config.DefaultLimits())
		if err := os.WriteFile(filepath.Join(env.root, "f1.txt"), []byte("one1\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(env.root, "f2.txt"), []byte("one2\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		var calls int32
		var reqMu sync.Mutex
		var requests []provider.Request
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			reqMu.Lock()
			requests = append(requests, req)
			reqMu.Unlock()
			if atomic.AddInt32(&calls, 1) == 1 {
				return batchToolResult(
					toolCall("call-a", "read", map[string]any{"path": "f1.txt"}),
					toolCall("call-b", "read", map[string]any{"path": "f2.txt"}),
				), nil
			}
			return finalResult("done", "stop"), nil
		})
		env.sup.streamer = streamer
		env.sup.testCrash = func(stage string) bool { return stage == "before_tool_commit" }
		env.start()
		waitRuntimeGone(t, env.sup)
		wc, err := env.st.GetWorkerContext(env.id)
		if err != nil || len(wc.ToolCalls) != 2 || len(wc.Messages) != 3 {
			t.Fatalf("pre-checkpoint context = %+v err=%v", wc, err)
		}
		for i, row := range wc.ToolCalls {
			if row.State != model.ToolCallRunning {
				t.Fatalf("read row %d state = %s, want running", i, row.State)
			}
		}
		if err := os.WriteFile(filepath.Join(env.root, "f1.txt"), []byte("two1\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(env.root, "f2.txt"), []byte("two2\n"), 0o600); err != nil {
			t.Fatal(err)
		}
		recoverEnv(t, env, streamer)
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after replayed reads")
		if done.Result != "done" || done.Turn != 2 || atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("worker = %+v calls=%d", done, calls)
		}
		reqMu.Lock()
		finalMessages := append([]provider.Message(nil), requests[1].Messages...)
		reqMu.Unlock()
		toolMsgs := toolMessages(t, finalMessages)
		if len(toolMsgs) != 2 || toolMsgs[0].ToolCallID != "call-a" || toolMsgs[1].ToolCallID != "call-b" {
			t.Fatalf("replayed tool messages = %+v", toolMsgs)
		}
		for i, want := range []string{"two1\n", "two2\n"} {
			body := toolResultBody(t, toolMsgs[i])
			if body["ok"] != true || body["content"] != want {
				t.Fatalf("replayed read %d = %v, want %q", i, body, want)
			}
		}
	})
}

func TestPostRenameParentSyncFailureInterruptsUnknownWithoutReplay(t *testing.T) {
	cases := []struct {
		name      string
		tool      string
		args      map[string]any
		prepare   func(t *testing.T, root string)
		wantFinal string
	}{
		{
			name: "write", tool: "write",
			args:      map[string]any{"path": "created.txt", "content": "x"},
			wantFinal: "x",
		},
		{
			name: "edit", tool: "edit",
			args: map[string]any{"path": "target.txt", "old_string": "old", "new_string": "new"},
			prepare: func(t *testing.T, root string) {
				if err := os.WriteFile(filepath.Join(root, "target.txt"), []byte("old"), 0o600); err != nil {
					t.Fatal(err)
				}
			},
			wantFinal: "new",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var calls int32
			streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
				atomic.AddInt32(&calls, 1)
				return batchToolResult(toolCall("call-mut", tc.tool, tc.args)), nil
			})
			env := newAgentEnv(t, streamer, "post-rename failure", config.DefaultLimits())
			if tc.prepare != nil {
				tc.prepare(t, env.root)
			}
			var logMu sync.Mutex
			var logs []string
			env.sup.logf = func(level, source, message string) {
				logMu.Lock()
				logs = append(logs, message)
				logMu.Unlock()
			}
			env.sup.testRegistryHook = func(reg *tools.Registry) {
				reg.SetTestSyncDir(func(string) error {
					return errors.New("simulated parent directory fsync failure")
				})
			}
			env.start()
			done := env.wait(func(w model.Worker) bool { return w.Status == "interrupted" }, "interrupted unknown mutation")
			waitRuntimeGone(t, env.sup)
			if done.Result != "" || done.Error != model.UnknownToolError(tc.tool) || atomic.LoadInt32(&calls) != 1 {
				t.Fatalf("worker = %+v calls=%d", done, calls)
			}
			if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
				t.Fatalf("interrupted context not cleaned: %v", err)
			}
			raw, err := os.ReadFile(filepath.Join(env.st.CanonicalDataDir(), "tasks", env.id+".jsonl"))
			if err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(string(raw), `"state":"unknown"`) || !strings.Contains(string(raw), `"toolName":"`+tc.tool+`"`) {
				t.Fatalf("unknown tool diagnostic not retained: %s", raw)
			}
			logMu.Lock()
			logText := strings.Join(logs, "\n")
			logMu.Unlock()
			if !strings.Contains(logText, "simulated parent directory fsync failure") {
				t.Fatalf("missing internal diagnostic log: %q", logText)
			}
			path := "created.txt"
			if tc.tool == "edit" {
				path = "target.txt"
			}
			if got := readFileString(t, filepath.Join(env.root, path)); got != tc.wantFinal {
				t.Fatalf("renamed mutation content = %q, want %q", got, tc.wantFinal)
			}
			recoverEnv(t, env, streamer)
			time.Sleep(80 * time.Millisecond)
			if atomic.LoadInt32(&calls) != 1 {
				t.Fatalf("interrupted mutation replayed: calls=%d", calls)
			}
			rec, err := env.st.GetWorker(env.id)
			if err != nil || rec.Status != "interrupted" || rec.Error != model.UnknownToolError(tc.tool) {
				t.Fatalf("worker after recovery = %+v err=%v", rec.Worker, err)
			}
		})
	}
}

func TestAbortReadSegmentJoinsAndDiscardsResults(t *testing.T) {
	env := newAgentEnv(t, nil, "abort reads", config.DefaultLimits())
	for i := 1; i <= 4; i++ {
		path := filepath.Join(env.root, "r"+string(rune('0'+i))+".txt")
		if err := os.WriteFile(path, []byte("data"+string(rune('0'+i))+"\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return batchToolResult(
			toolCall("call-r-1", "read", map[string]any{"path": "r1.txt"}),
			toolCall("call-r-2", "read", map[string]any{"path": "r2.txt"}),
			toolCall("call-r-3", "read", map[string]any{"path": "r3.txt"}),
			toolCall("call-r-4", "read", map[string]any{"path": "r4.txt"}),
		), nil
	})
	env.sup.streamer = streamer
	started := make(chan string, 4)
	var active, doneCount atomic.Int32
	env.sup.testToolHook = func(ctx context.Context, phase, callID, toolName string) {
		if phase == "start" {
			active.Add(1)
			started <- callID
			select {
			case <-ctx.Done():
			case <-time.After(2 * time.Second):
			}
			return
		}
		active.Add(-1)
		doneCount.Add(1)
	}
	env.start()
	for i := 0; i < 4; i++ {
		select {
		case <-started:
		case <-time.After(5 * time.Second):
			t.Fatalf("only %d read hooks started", i)
		}
	}
	abortCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	worker, err := env.sup.Abort(abortCtx, env.id)
	if err != nil || worker.Status != "cancelled" || worker.Result != "" || worker.Error != "" || worker.CurrentActivity != "" {
		t.Fatalf("abort = %+v err=%v", worker, err)
	}
	if active.Load() != 0 || doneCount.Load() != 4 {
		t.Fatalf("read hooks not joined before abort returned: active=%d done=%d", active.Load(), doneCount.Load())
	}
	if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("cancelled worker context still present: %v", err)
	}
	raw, err := os.ReadFile(filepath.Join(env.st.CanonicalDataDir(), "tasks", env.id+".jsonl"))
	if err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"call-r-1", "call-r-2", "call-r-3", "call-r-4"} {
		if strings.Contains(string(raw), id) {
			t.Fatalf("tool call id %s persisted after abort: %s", id, raw)
		}
	}
	time.Sleep(60 * time.Millisecond)
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "cancelled" || rec.CurrentActivity != "" || atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("late update after abort: rec=%+v err=%v calls=%d", rec.Worker, err, calls)
	}
}
