package agent

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

func batchToolResult(calls ...provider.ToolCall) provider.Result {
	return provider.Result{
		Message:      provider.Message{Role: "assistant", ToolCalls: calls},
		Usage:        provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10},
		FinishReason: "tool_calls",
	}
}

func toolCall(id, name string, args any) provider.ToolCall {
	raw, err := json.Marshal(args)
	if err != nil {
		panic(err)
	}
	return provider.ToolCall{
		ID: id, Type: "function",
		Function: provider.ToolCallFunction{Name: name, Arguments: string(raw)},
	}
}

func toolMessages(t *testing.T, messages []provider.Message) []provider.Message {
	t.Helper()
	out := make([]provider.Message, 0)
	for _, m := range messages {
		if m.Role == "tool" {
			out = append(out, m)
		}
	}
	return out
}

func toolResultBody(t *testing.T, message provider.Message) map[string]any {
	t.Helper()
	var body map[string]any
	if err := json.Unmarshal([]byte(message.Content), &body); err != nil {
		t.Fatalf("tool %s result is not JSON: %q err=%v", message.ToolCallID, message.Content, err)
	}
	return body
}

func waitHookGate(ctx context.Context, gate <-chan struct{}) {
	select {
	case <-gate:
	case <-ctx.Done():
	case <-time.After(800 * time.Millisecond):
	}
}

func TestOrderedReadSegmentsAroundMutation(t *testing.T) {
	env := newAgentEnv(t, nil, "ordered reads", config.DefaultLimits())
	for name, content := range map[string]string{
		"a.txt": "A\n", "b.txt": "B\n", "c.txt": "old\n", "d.txt": "D\n",
	} {
		if err := os.WriteFile(filepath.Join(env.root, name), []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	var calls int32
	var doneTools, doneAtProvider int32
	var reqMu sync.Mutex
	var requests []provider.Request
	env.sup.streamer = streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		reqMu.Lock()
		requests = append(requests, req)
		reqMu.Unlock()
		if atomic.AddInt32(&calls, 1) == 1 {
			return batchToolResult(
				toolCall("call-1", "read", map[string]any{"path": "a.txt"}),
				toolCall("call-2", "read", map[string]any{"path": "b.txt"}),
				toolCall("call-3", "edit", map[string]any{"path": "c.txt", "old_string": "old\n", "new_string": "new\n"}),
				toolCall("call-4", "read", map[string]any{"path": "c.txt"}),
				toolCall("call-5", "read", map[string]any{"path": "d.txt"}),
			), nil
		}
		atomic.StoreInt32(&doneAtProvider, atomic.LoadInt32(&doneTools))
		return finalResult("done", "stop"), nil
	})

	var mu sync.Mutex
	var events []string
	activeReads, maxReads, activeMut := 0, 0, 0
	violation := ""
	call2Done, call5Done := make(chan struct{}), make(chan struct{})
	editStarted, editRelease := make(chan struct{}), make(chan struct{})
	startedCounts := map[string]int{}
	hook := func(ctx context.Context, phase, callID, toolName string) {
		blockEdit := false
		if phase == "start" {
			mu.Lock()
			events = append(events, "start:"+callID)
			startedCounts[callID]++
			if toolName == "read" {
				if activeMut != 0 && violation == "" {
					violation = "read started while mutation active: " + callID
				}
				activeReads++
				if activeReads > maxReads {
					maxReads = activeReads
				}
			} else {
				if (activeReads != 0 || activeMut != 0) && violation == "" {
					violation = "mutation overlapped another call: " + callID
				}
				activeMut++
			}
			mu.Unlock()
			switch callID {
			case "call-1":
				// Force call-2 to finish before call-1 completes yet keep
				// the durable/model-visible result order unchanged.
				waitHookGate(ctx, call2Done)
			case "call-4":
				waitHookGate(ctx, call5Done)
			case "call-3":
				close(editStarted)
				blockEdit = true
			}
		} else {
			mu.Lock()
			events = append(events, "done:"+callID)
			atomic.AddInt32(&doneTools, 1)
			if toolName == "read" {
				activeReads--
			} else {
				activeMut--
			}
			mu.Unlock()
			if callID == "call-2" {
				close(call2Done)
			}
			if callID == "call-5" {
				close(call5Done)
			}
		}
		if blockEdit {
			select {
			case <-editRelease:
			case <-ctx.Done():
			case <-time.After(2 * time.Second):
			}
		}
	}
	env.sup.testToolHook = hook
	env.start()

	select {
	case <-editStarted:
	case <-time.After(5 * time.Second):
		t.Fatal("edit never started")
	}
	mu.Lock()
	eventsAtEdit := append([]string(nil), events...)
	startsBeforeRelease := len(startedCounts)
	mu.Unlock()
	if len(eventsAtEdit) < 3 {
		t.Fatalf("events before edit release = %v", eventsAtEdit)
	}
	time.Sleep(40 * time.Millisecond)
	mu.Lock()
	if len(startedCounts) != startsBeforeRelease {
		mu.Unlock()
		close(editRelease)
		t.Fatalf("later calls started while edit was executing: %v", events)
	}
	mu.Unlock()
	close(editRelease)

	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after ordered segments")
	if done.Result != "done" || done.Error != "" || atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("worker = %+v calls=%d", done, calls)
	}
	if atomic.LoadInt32(&doneAtProvider) != 5 {
		t.Fatalf("next provider request started before all tool results were done: %d", doneAtProvider)
	}
	mu.Lock()
	if violation != "" {
		t.Fatalf("concurrency invariant violated: %s events=%v", violation, events)
	}
	if maxReads < 2 || maxReads > maxReadToolConcurrency {
		t.Fatalf("max concurrent reads = %d, want 2..%d events=%v", maxReads, maxReadToolConcurrency, events)
	}
	pos := func(want string) int {
		for i, event := range events {
			if event == want {
				return i
			}
		}
		return -1
	}
	for _, before := range []string{"done:call-1", "done:call-2"} {
		if p := pos(before); p < 0 || p > pos("start:call-3") {
			t.Fatalf("%s must precede edit start: %v", before, events)
		}
	}
	if pos("start:call-3") < 0 || pos("start:call-3") > pos("done:call-3") {
		t.Fatalf("edit event ordering = %v", events)
	}
	for _, after := range []string{"start:call-4", "start:call-5"} {
		if p := pos(after); p < 0 || p < pos("done:call-3") {
			t.Fatalf("%s must follow edit completion: %v", after, events)
		}
	}
	if pos("done:call-2") > pos("done:call-1") || pos("done:call-5") > pos("done:call-4") {
		t.Fatalf("expected out-of-order completion within each read pair: %v", events)
	}
	mu.Unlock()

	if got := readFileString(t, filepath.Join(env.root, "c.txt")); got != "new\n" {
		t.Fatalf("c.txt = %q, want new content", got)
	}
	reqMu.Lock()
	finalMessages := append([]provider.Message(nil), requests[1].Messages...)
	reqMu.Unlock()
	toolMsgs := toolMessages(t, finalMessages)
	wantOrder := []string{"call-1", "call-2", "call-3", "call-4", "call-5"}
	if len(toolMsgs) != len(wantOrder) {
		t.Fatalf("tool messages = %d, want %d: %+v", len(toolMsgs), len(wantOrder), toolMsgs)
	}
	for i, id := range wantOrder {
		if toolMsgs[i].ToolCallID != id {
			t.Fatalf("tool message %d id = %q, want %q", i, toolMsgs[i].ToolCallID, id)
		}
	}
	for i, want := range []string{"A\n", "B\n", "new\n", "D\n"} {
		idx := []int{0, 1, 3, 4}[i]
		body := toolResultBody(t, toolMsgs[idx])
		if body["ok"] != true || body["content"] != want {
			t.Fatalf("read result %s = %v, want content %q", wantOrder[idx], body, want)
		}
	}
	if body := toolResultBody(t, toolMsgs[2]); body["ok"] != true || body["changed"] != true {
		t.Fatalf("edit result = %v", body)
	}
}

func TestReadSegmentsBoundedAtBatchEdges(t *testing.T) {
	env := newAgentEnv(t, nil, "edge barriers", config.DefaultLimits())
	callsList := []provider.ToolCall{
		toolCall("call-w", "write", map[string]any{"path": "out.txt", "content": "seed\n"}),
	}
	for i := 1; i <= 6; i++ {
		callsList = append(callsList, toolCall(
			"call-r"+string(rune('0'+i)), "read", map[string]any{"path": "out.txt"},
		))
	}
	callsList = append(callsList, toolCall("call-b", "bash", map[string]any{"command": "printf bash > log.txt"}))
	var calls int32
	var reqMu sync.Mutex
	var requests []provider.Request
	env.sup.streamer = streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		reqMu.Lock()
		requests = append(requests, req)
		reqMu.Unlock()
		if atomic.AddInt32(&calls, 1) == 1 {
			return batchToolResult(callsList...), nil
		}
		return finalResult("done", "stop"), nil
	})

	var mu sync.Mutex
	activeReads, maxReads, activeMut := 0, 0, 0
	violation := ""
	var readCount atomic.Int32
	readGate := make(chan struct{})
	hook := func(ctx context.Context, phase, callID, toolName string) {
		if phase == "start" {
			mu.Lock()
			if toolName == "read" {
				if activeMut != 0 && violation == "" {
					violation = "read overlapped mutation " + callID
				}
				activeReads++
				if activeReads > maxReads {
					maxReads = activeReads
				}
				if activeReads > maxReadToolConcurrency && violation == "" {
					violation = "read concurrency exceeded limit"
				}
			} else {
				if (activeReads != 0 || activeMut != 0) && violation == "" {
					violation = "mutation overlapped " + callID
				}
				activeMut++
			}
			mu.Unlock()
			if toolName == "read" && callID >= "call-r1" && callID <= "call-r4" {
				if readCount.Add(1) == 4 {
					close(readGate)
				}
				waitHookGate(ctx, readGate)
			}
			if toolName == "write" || toolName == "bash" {
				select {
				case <-ctx.Done():
				case <-time.After(40 * time.Millisecond):
				}
			}
			return
		}
		mu.Lock()
		if toolName == "read" {
			activeReads--
		} else {
			activeMut--
		}
		mu.Unlock()
	}
	env.sup.testToolHook = hook
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after edge batch")
	if done.Result != "done" || done.Error != "" || atomic.LoadInt32(&calls) != 2 {
		t.Fatalf("worker = %+v calls=%d", done, calls)
	}
	mu.Lock()
	if violation != "" {
		t.Fatalf("invariant violated: %s", violation)
	}
	if maxReads != maxReadToolConcurrency {
		t.Fatalf("max concurrent reads = %d, want %d", maxReads, maxReadToolConcurrency)
	}
	mu.Unlock()
	if got := readFileString(t, filepath.Join(env.root, "out.txt")); got != "seed\n" {
		t.Fatalf("out.txt = %q", got)
	}
	if got := readFileString(t, filepath.Join(env.root, "log.txt")); got != "bash" {
		t.Fatalf("log.txt = %q", got)
	}
	reqMu.Lock()
	finalMessages := append([]provider.Message(nil), requests[1].Messages...)
	reqMu.Unlock()
	toolMsgs := toolMessages(t, finalMessages)
	if len(toolMsgs) != len(callsList) {
		t.Fatalf("tool messages = %d, want %d", len(toolMsgs), len(callsList))
	}
	for i, call := range callsList {
		if toolMsgs[i].ToolCallID != call.ID {
			t.Fatalf("tool message order[%d] = %q, want %q", i, toolMsgs[i].ToolCallID, call.ID)
		}
	}
	for i := 1; i <= 6; i++ {
		body := toolResultBody(t, toolMsgs[i])
		if body["ok"] != true || body["content"] != "seed\n" {
			t.Fatalf("read %d result = %v", i, body)
		}
	}
	if body := toolResultBody(t, toolMsgs[0]); body["ok"] != true || body["created"] != true {
		t.Fatalf("write result = %v", body)
	}
	if body := toolResultBody(t, toolMsgs[len(toolMsgs)-1]); body["ok"] != true {
		t.Fatalf("bash result = %v", body)
	}
}
