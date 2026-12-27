package store

import (
	"encoding/json"
	"errors"
	"strings"
	"testing"

	"collab/node/internal/model"
)

func messageWithJSONSize(t *testing.T, role string, size int) model.ContextMessage {
	t.Helper()
	base, err := json.Marshal(model.ContextMessage{Role: role, Content: "x"})
	if err != nil {
		t.Fatal(err)
	}
	if size < len(base) {
		t.Fatalf("requested message size %d below overhead %d", size, len(base))
	}
	return model.ContextMessage{Role: role, Content: strings.Repeat("x", size-len(base)+1)}
}

func TestContextByteCacheExactLimitOverflowAndSnapshotLoad(t *testing.T) {
	rec := testWorkerRecord("w-context-limit", "running", "limit")
	first := messageWithJSONSize(t, "system", 40)
	second := messageWithJSONSize(t, "user", model.MaxPersistedWorkerContextBytes-40)
	messages := []model.ContextMessage{first, second}
	size, err := contextMessagesBytes(messages)
	if err != nil || size != model.MaxPersistedWorkerContextBytes {
		t.Fatalf("exact messages size = %d err=%v, want %d", size, err, model.MaxPersistedWorkerContextBytes)
	}

	st := &taskState{rec: rec}
	if err := applyTaskOps(st, []taskOp{{Op: "context.put", Context: &model.WorkerContext{Messages: messages}}}); err != nil {
		t.Fatalf("context.put exact limit: %v", err)
	}
	if st.contextBytes != model.MaxPersistedWorkerContextBytes {
		t.Fatalf("cached context bytes = %d", st.contextBytes)
	}
	extra := []model.ContextMessage{{Role: "user", Content: "y"}}
	if err := applyTaskOps(st, []taskOp{{Op: "context.messages_append", Messages: &extra}}); !errors.Is(err, ErrContextTooLarge) {
		t.Fatalf("append over limit err = %v, want ErrContextTooLarge", err)
	}
	if len(st.context.Messages) != 2 || st.contextBytes != model.MaxPersistedWorkerContextBytes {
		t.Fatalf("failed append mutated state: messages=%d bytes=%d", len(st.context.Messages), st.contextBytes)
	}

	// Incremental appends that exactly fill the cap succeed, then the next byte fails.
	base := []model.ContextMessage{first}
	baseSize, err := contextMessagesBytes(base)
	if err != nil {
		t.Fatal(err)
	}
	fill := messageWithJSONSize(t, "assistant", model.MaxPersistedWorkerContextBytes-baseSize)
	inc := &taskState{rec: rec}
	if err := applyTaskOps(inc, []taskOp{{Op: "context.put", Context: &model.WorkerContext{Messages: base}}}); err != nil {
		t.Fatal(err)
	}
	if err := applyTaskOps(inc, []taskOp{{Op: "context.messages_append", Messages: &[]model.ContextMessage{fill}}}); err != nil {
		t.Fatalf("exact incremental append: %v", err)
	}
	if inc.contextBytes != model.MaxPersistedWorkerContextBytes {
		t.Fatalf("incremental bytes = %d, want %d", inc.contextBytes, model.MaxPersistedWorkerContextBytes)
	}
	if err := applyTaskOps(inc, []taskOp{{Op: "context.messages_append", Messages: &extra}}); !errors.Is(err, ErrContextTooLarge) {
		t.Fatalf("incremental overflow err = %v", err)
	}

	// Snapshot loading computes the cache once and rejects oversized corrupt snapshots.
	exactSnap := taskSnapshot{Version: taskSnapshotVersion, Worker: rec, Context: &model.WorkerContext{Messages: messages}}
	loaded, err := taskStateFromSnapshot(exactSnap, "task.jsonl", 1)
	if err != nil || loaded.contextBytes != model.MaxPersistedWorkerContextBytes {
		t.Fatalf("load exact snapshot bytes=%d err=%v", loaded.contextBytes, err)
	}
	corruptSnap := exactSnap
	corruptSnap.Context = &model.WorkerContext{Messages: append(append([]model.ContextMessage{}, messages...), model.ContextMessage{Role: "user", Content: "z"})}
	if _, err := taskStateFromSnapshot(corruptSnap, "task.jsonl", 1); !errors.Is(err, ErrContextTooLarge) {
		t.Fatalf("load oversized snapshot err = %v, want ErrContextTooLarge", err)
	}
}

func TestValidateWorkerContextRejectsOutOfOrderToolResults(t *testing.T) {
	rec := testWorkerRecord("w-order", "running", "order")
	callA := model.ContextToolCall{ID: "a", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: "{}"}}
	callB := model.ContextToolCall{ID: "b", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: "{}"}}
	completed := model.WorkerContext{
		AwaitingModel: true,
		Messages: []model.ContextMessage{
			{Role: "system", Content: "s"},
			{Role: "user", Content: "u"},
			{Role: "assistant", ToolCalls: []model.ContextToolCall{callA, callB}},
			{Role: "tool", ToolCallID: "b", Content: "{}"},
			{Role: "tool", ToolCallID: "a", Content: "{}"},
		},
	}
	if err := ValidateWorkerContext(rec, completed); !errors.Is(err, ErrContextState) {
		t.Fatalf("completed out-of-order tool history err = %v", err)
	}
	active := completed
	active.AwaitingModel = false
	active.ToolCalls = []model.WorkerToolCall{
		{AssistantOrdinal: 2, CallIndex: 0, CallID: "a", ToolName: "read", State: model.ToolCallDone, ResultOrdinal: 4},
		{AssistantOrdinal: 2, CallIndex: 1, CallID: "b", ToolName: "read", State: model.ToolCallDone, ResultOrdinal: 3},
	}
	if err := ValidateWorkerContext(rec, active); !errors.Is(err, ErrContextState) {
		t.Fatalf("active out-of-order tool results err = %v", err)
	}
}

func BenchmarkContextMessageAppend(b *testing.B) {
	rec := testWorkerRecord("w-bench", "running", "bench")
	messages := make([]model.ContextMessage, 0, 256)
	for i := 0; i < 256; i++ {
		messages = append(messages, model.ContextMessage{Role: "assistant", Content: strings.Repeat("x", 128)})
	}
	st := &taskState{rec: rec}
	if err := applyTaskOps(st, []taskOp{{Op: "context.put", Context: &model.WorkerContext{Messages: messages}}}); err != nil {
		b.Fatal(err)
	}
	msg := []model.ContextMessage{{Role: "tool", ToolCallID: "call", Content: strings.Repeat("y", 256)}}
	for b.Loop() {
		if st.contextBytes > model.MaxPersistedWorkerContextBytes-4096 {
			st.context.Messages = append([]model.ContextMessage{}, messages...)
			st.contextBytes = 0
			if err := applyTaskOps(st, []taskOp{{Op: "context.put", Context: &model.WorkerContext{Messages: messages}}}); err != nil {
				b.Fatal(err)
			}
		}
		if err := applyTaskOps(st, []taskOp{{Op: "context.messages_append", Messages: &msg}}); err != nil {
			b.Fatal(err)
		}
	}
}
