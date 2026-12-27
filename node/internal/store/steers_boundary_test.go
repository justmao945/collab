package store

import (
	"errors"
	"testing"

	"collab/node/internal/model"
)

func TestApplyWorkerSteersRejectsUnresolvedReadLedger(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := env.createWorker("w-steer-boundary", "queued", "steer boundary")
	if started, err := env.st.StartWorker(&rec, initialMessages("steer boundary")); err != nil || !started {
		t.Fatalf("StartWorker = started=%v err=%v", started, err)
	}
	assistant := model.ContextMessage{
		Role: "assistant",
		ToolCalls: []model.ContextToolCall{
			{ID: "call-a", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{"path":"a.txt"}`}},
			{ID: "call-b", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{"path":"b.txt"}`}},
		},
	}
	_, ordinal, err := env.st.CommitAssistantRound("w-steer-boundary", assistant, 10, 5, 0, true, 100)
	if err != nil {
		t.Fatalf("CommitAssistantRound: %v", err)
	}
	if _, err := env.st.MarkReadToolCallsRunning("w-steer-boundary", ordinal, []int{0, 1}); err != nil {
		t.Fatalf("MarkReadToolCallsRunning: %v", err)
	}
	if _, _, err := env.st.CommitToolResult("w-steer-boundary", ordinal, 0, model.ContextMessage{
		Role: "tool", ToolCallID: "call-a", Content: `{"ok":true,"content":"a"}`,
	}, nil, nil); err != nil {
		t.Fatalf("CommitToolResult call-a: %v", err)
	}
	if _, err := env.st.AcceptWorkerSteer("steer-early", "w-steer-boundary", "early steer"); err != nil {
		t.Fatalf("AcceptWorkerSteer: %v", err)
	}

	// call-b is still running even though call-a is done: applying a steer now
	// would interleave a user message with unresolved tool results.
	if _, _, err := env.st.ApplyWorkerSteersWithContext("w-steer-boundary"); !errors.Is(err, ErrContextState) {
		t.Fatalf("early steer apply err = %v, want ErrContextState", err)
	}
	steers, err := env.st.ListWorkerSteers("w-steer-boundary")
	if err != nil || len(steers) != 1 || steers[0].AppliedAt != "" {
		t.Fatalf("steer mutated after rejected apply: %+v err=%v", steers, err)
	}
	pending, err := env.st.ListPendingSteers("w-steer-boundary")
	if err != nil || len(pending) != 1 {
		t.Fatalf("pending steers after rejected apply = %+v err=%v", pending, err)
	}
	ctx, err := env.st.GetWorkerContext("w-steer-boundary")
	if err != nil || len(ctx.Messages) != 4 || ctx.Messages[len(ctx.Messages)-1].Role != "tool" {
		t.Fatalf("context mutated after rejected apply: %+v err=%v", ctx, err)
	}

	if _, _, err := env.st.CommitToolResult("w-steer-boundary", ordinal, 1, model.ContextMessage{
		Role: "tool", ToolCallID: "call-b", Content: `{"ok":true,"content":"b"}`,
	}, nil, nil); err != nil {
		t.Fatalf("CommitToolResult call-b: %v", err)
	}
	applied, messages, err := env.st.ApplyWorkerSteersWithContext("w-steer-boundary")
	if err != nil || len(applied) != 1 || applied[0].RequestID != "steer-early" ||
		len(messages) != 1 || messages[0].Content != "early steer" {
		t.Fatalf("steer apply after all rows done = %+v messages=%+v err=%v", applied, messages, err)
	}
	steers, err = env.st.ListWorkerSteers("w-steer-boundary")
	if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
		t.Fatalf("steer not applied after ledger completion: %+v err=%v", steers, err)
	}
	ctx, err = env.st.GetWorkerContext("w-steer-boundary")
	if err != nil || len(ctx.Messages) != 6 || ctx.Messages[5].Role != "user" || ctx.Messages[5].Content != "early steer" {
		t.Fatalf("context after completed steer apply = %+v err=%v", ctx, err)
	}
}
