package store

import (
	"encoding/json"
	"errors"
	"testing"
	"time"

	"collab/node/internal/model"
)

func rawExec(t *testing.T, st *Store, query string, args ...any) {
	t.Helper()
	st.mu.Lock()
	defer st.mu.Unlock()
	if _, err := st.db.Exec(query, args...); err != nil {
		t.Fatalf("raw exec: %v", err)
	}
}

func findChangedWorker(changed []model.Worker, id string) *model.Worker {
	for i := range changed {
		if changed[i].ID == id {
			return &changed[i]
		}
	}
	return nil
}

func commitReadTool(t *testing.T, st *Store, id string, running bool) {
	t.Helper()
	assistant := model.ContextMessage{
		Role: "assistant",
		ToolCalls: []model.ContextToolCall{{
			ID: "call-" + id, Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{"path":"f.txt"}`},
		}},
	}
	if _, _, _, err := st.CommitAssistantRound(id, assistant, 10, 2, 0, true, 1); err != nil {
		t.Fatalf("commit assistant for %s: %v", id, err)
	}
	if running {
		if _, _, err := st.MarkToolRunning(id, 2, 0); err != nil {
			t.Fatalf("mark running for %s: %v", id, err)
		}
	}
}

func TestPlanWorkerRecoveryMatrix(t *testing.T) {
	st := openTestStore(t, 100)
	now := time.Now().UTC().Format(time.RFC3339Nano)

	// Untouched queued Worker.
	q := queuedWorkerRecord("w-queued")
	if _, err := st.CreateWorker(&q); err != nil {
		t.Fatal(err)
	}
	// Queued Worker with stray internal rows must fail closed to interrupted.
	stray := queuedWorkerRecord("w-stray")
	if _, err := st.CreateWorker(&stray); err != nil {
		t.Fatal(err)
	}
	rawExec(t, st, `INSERT INTO worker_contexts(worker_id,last_prompt_tokens,awaiting_model,updated_at) VALUES(?,0,1,?)`, stray.ID, now)

	startContextWorker(t, st, "w-awaiting")

	startContextWorker(t, st, "w-pending")
	commitReadTool(t, st, "w-pending", false)

	startContextWorker(t, st, "w-read-running")
	commitReadTool(t, st, "w-read-running", true)

	startContextWorker(t, st, "w-done")
	commitReadTool(t, st, "w-done", true)
	if _, _, _, err := st.CommitToolResult("w-done", 2, 0, model.ContextMessage{Role: "tool", ToolCallID: "call-w-done", Content: "ok"}, nil, nil); err != nil {
		t.Fatal(err)
	}

	for _, tc := range []struct{ id, tool string }{
		{"w-edit", "edit"}, {"w-write", "write"}, {"w-bash", "bash"},
	} {
		startContextWorker(t, st, tc.id)
		assistant := model.ContextMessage{
			Role: "assistant",
			ToolCalls: []model.ContextToolCall{{
				ID: "call-" + tc.id, Type: "function", Function: model.ContextToolFunction{Name: tc.tool, Arguments: `{}`},
			}},
		}
		if _, _, _, err := st.CommitAssistantRound(tc.id, assistant, 10, 2, 0, true, 1); err != nil {
			t.Fatalf("commit %s: %v", tc.tool, err)
		}
		if _, _, err := st.MarkToolRunning(tc.id, 2, 0); err != nil {
			t.Fatalf("mark %s running: %v", tc.tool, err)
		}
	}

	startContextWorker(t, st, "w-unknown-state")
	commitReadTool(t, st, "w-unknown-state", false)
	rawExec(t, st, `UPDATE worker_tool_calls SET state = 'unknown' WHERE worker_id = ?`, "w-unknown-state")

	startContextWorker(t, st, "w-corrupt-json")
	rawExec(t, st, `UPDATE worker_messages SET message_json = '{' WHERE worker_id = ? AND ordinal = 0`, "w-corrupt-json")

	missing := queuedWorkerRecord("w-missing-context")
	missing.Status = "running"
	if _, err := st.CreateWorker(&missing); err != nil {
		t.Fatal(err)
	}

	terminals := []struct{ id, status string }{
		{"w-t-idle", "idle"}, {"w-t-failed", "failed"}, {"w-t-interrupted", "interrupted"},
		{"w-t-cancelled", "cancelled"}, {"w-t-dead", "dead"},
	}
	for _, tc := range terminals {
		rec := queuedWorkerRecord(tc.id)
		rec.Status = tc.status
		if _, err := st.CreateWorker(&rec); err != nil {
			t.Fatal(err)
		}
	}

	changed, err := st.PlanWorkerRecovery(time.Now())
	if err != nil {
		t.Fatalf("PlanWorkerRecovery: %v", err)
	}
	if findChangedWorker(changed, "w-queued") != nil {
		t.Fatalf("queued worker unexpectedly changed: %+v", changed)
	}
	if got := findChangedWorker(changed, "w-stray"); got == nil || got.Status != "interrupted" ||
		got.Error != model.WorkerContextInconsistentError {
		t.Fatalf("queued stray recovery = %+v", got)
	}
	if rawWorkerRowCount(t, st, "worker_contexts", "w-stray") != 0 ||
		rawWorkerRowCount(t, st, "worker_messages", "w-stray") != 0 ||
		rawWorkerRowCount(t, st, "worker_tool_calls", "w-stray") != 0 {
		t.Fatalf("queued stray context rows not cleaned")
	}
	for _, id := range []string{"w-awaiting", "w-pending", "w-read-running", "w-done"} {
		got := findChangedWorker(changed, id)
		if got == nil || got.Status != "running" || got.CurrentActivity != "Resuming" {
			t.Fatalf("resumable %s = %+v", id, got)
		}
		rec, err := st.GetWorker(id)
		if err != nil || rec.Status != "running" || rec.CurrentActivity != "Resuming" {
			t.Fatalf("stored resumable %s = %+v err %v", id, rec.Worker, err)
		}
	}
	wc, err := st.GetWorkerContext("w-awaiting")
	if err != nil || !wc.AwaitingModel {
		t.Fatalf("awaiting context = %+v err %v", wc, err)
	}
	wc, _ = st.GetWorkerContext("w-pending")
	if len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallPending {
		t.Fatalf("pending context = %+v", wc)
	}
	wc, _ = st.GetWorkerContext("w-read-running")
	if len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].ToolName != "read" {
		t.Fatalf("read-only running context = %+v", wc)
	}
	wc, _ = st.GetWorkerContext("w-done")
	if len(wc.ToolCalls) != 1 || wc.ToolCalls[0].State != model.ToolCallDone || wc.ToolCalls[0].ResultOrdinal != 3 {
		t.Fatalf("done context = %+v", wc)
	}

	for _, tc := range []struct{ id, tool string }{
		{"w-edit", "edit"}, {"w-write", "write"}, {"w-bash", "bash"},
	} {
		got := findChangedWorker(changed, tc.id)
		if got == nil || got.Status != "interrupted" || got.Error != model.UnknownToolError(tc.tool) {
			t.Fatalf("mutating running %s = %+v", tc.id, got)
		}
		if rawWorkerRowCount(t, st, "worker_contexts", tc.id) != 0 ||
			rawWorkerRowCount(t, st, "worker_messages", tc.id) != 0 {
			t.Fatalf("interrupted %s context/messages not cleaned", tc.id)
		}
		states := rawLedgerStates(t, st, tc.id)
		if len(states) != 1 || states[0] != model.ToolCallUnknown {
			t.Fatalf("interrupted %s ledger states = %v, want preserved unknown row", tc.id, states)
		}
		if _, err := st.GetWorkerContext(tc.id); !errors.Is(err, ErrNotFound) {
			t.Fatalf("interrupted %s GetWorkerContext err = %v", tc.id, err)
		}
	}
	gotUnknown := findChangedWorker(changed, "w-unknown-state")
	if gotUnknown == nil || gotUnknown.Status != "interrupted" || gotUnknown.Error != model.UnknownToolError("read") {
		t.Fatalf("unknown state recovery = %+v", gotUnknown)
	}
	if states := rawLedgerStates(t, st, "w-unknown-state"); len(states) != 1 || states[0] != model.ToolCallUnknown {
		t.Fatalf("unknown ledger states = %v", states)
	}
	for _, id := range []string{"w-corrupt-json", "w-missing-context"} {
		got := findChangedWorker(changed, id)
		if got == nil || got.Status != "interrupted" || got.Error != model.WorkerContextInconsistentError {
			t.Fatalf("inconsistent context %s = %+v", id, got)
		}
		if rawWorkerRowCount(t, st, "worker_contexts", id) != 0 ||
			rawWorkerRowCount(t, st, "worker_messages", id) != 0 ||
			rawWorkerRowCount(t, st, "worker_tool_calls", id) != 0 {
			t.Fatalf("inconsistent %s internal rows not cleaned", id)
		}
	}
	for _, tc := range terminals {
		rec, err := st.GetWorker(tc.id)
		if err != nil || rec.Status != tc.status {
			t.Fatalf("terminal %s changed: %+v err %v", tc.id, rec.Worker, err)
		}
		if findChangedWorker(changed, tc.id) != nil {
			t.Fatalf("terminal %s returned as changed", tc.id)
		}
	}
	activeRecs, err := st.ListRecoverableWorkers()
	if err != nil {
		t.Fatal(err)
	}
	for _, rec := range activeRecs {
		if rec.Status != "queued" && rec.Status != "running" {
			t.Fatalf("ListRecoverableWorkers returned %s", rec.Status)
		}
	}
	second, err := st.PlanWorkerRecovery(time.Now())
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range terminals {
		if findChangedWorker(second, tc.id) != nil {
			t.Fatalf("terminal %s revived on second plan", tc.id)
		}
	}
	if findChangedWorker(second, "w-stray") != nil || findChangedWorker(second, "w-edit") != nil || findChangedWorker(second, "w-bash") != nil {
		t.Fatalf("terminal interrupted workers returned on second plan: %+v", second)
	}
}

func TestValidateWorkerContextRejectsInconsistentState(t *testing.T) {
	rec := model.WorkerRecord{Worker: model.Worker{ID: "w"}}
	base := func() model.WorkerContext {
		return model.WorkerContext{
			AwaitingModel: false,
			Messages: []model.ContextMessage{
				{Role: "system", Content: "sys"},
				{Role: "user", Content: "brief"},
				{Role: "assistant", ToolCalls: []model.ContextToolCall{{
					ID: "c1", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{}`},
				}}},
				{Role: "tool", ToolCallID: "c1", Content: "ok"},
			},
			ToolCalls: []model.WorkerToolCall{{
				AssistantOrdinal: 2, CallIndex: 0, CallID: "c1", ToolName: "read", State: model.ToolCallDone, ResultOrdinal: 3,
			}},
		}
	}
	if err := ValidateWorkerContext(rec, base()); err != nil {
		t.Fatalf("valid context rejected: %v", err)
	}
	cases := []struct {
		name   string
		mutate func(*model.WorkerContext)
	}{
		{"missing initial system", func(wc *model.WorkerContext) { wc.Messages[0] = model.ContextMessage{Role: "user", Content: "sys"} }},
		{"awaiting with ledger", func(wc *model.WorkerContext) {
			wc.AwaitingModel = true
			wc.Messages = wc.Messages[:2]
		}},
		{"awaiting trailing assistant", func(wc *model.WorkerContext) {
			wc.AwaitingModel = true
			wc.ToolCalls = nil
			wc.Messages = []model.ContextMessage{
				{Role: "system", Content: "sys"},
				{Role: "user", Content: "brief"},
				{Role: "assistant", Content: "final"},
			}
		}},
		{"no assistant", func(wc *model.WorkerContext) {
			wc.Messages = wc.Messages[:2]
			wc.ToolCalls = nil
		}},
		{"missing ledger row", func(wc *model.WorkerContext) { wc.ToolCalls = nil }},
		{"ledger call mismatch", func(wc *model.WorkerContext) { wc.ToolCalls[0].CallID = "other" }},
		{"done missing result", func(wc *model.WorkerContext) { wc.ToolCalls[0].ResultOrdinal = -1 }},
		{"done bad result message", func(wc *model.WorkerContext) { wc.Messages[3].ToolCallID = "other" }},
		{"pending with result ordinal", func(wc *model.WorkerContext) { wc.ToolCalls[0].State = model.ToolCallPending }},
		{"trailing user before all results", func(wc *model.WorkerContext) {
			wc.ToolCalls[0].State = model.ToolCallPending
			wc.ToolCalls[0].ResultOrdinal = -1
			wc.Messages = wc.Messages[:3]
			wc.Messages = append(wc.Messages, model.ContextMessage{Role: "user", Content: "too early"})
		}},
		{"historical missing result", func(wc *model.WorkerContext) {
			wc.Messages = []model.ContextMessage{
				{Role: "system", Content: "sys"},
				{Role: "user", Content: "brief"},
				{Role: "assistant", ToolCalls: []model.ContextToolCall{{ID: "old", Function: model.ContextToolFunction{Name: "read", Arguments: `{}`}}}},
				{Role: "user", Content: "next"},
				{Role: "assistant", Content: "final"},
			}
			wc.ToolCalls = nil
		}},
		{"invalid role", func(wc *model.WorkerContext) {
			wc.Messages = append(wc.Messages, model.ContextMessage{Role: "weird"})
		}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			wc := base()
			tc.mutate(&wc)
			if err := ValidateWorkerContext(rec, wc); !errors.Is(err, ErrContextState) {
				t.Fatalf("ValidateWorkerContext err = %v, want ErrContextState", err)
			}
		})
	}
}

func TestWorkerContextJSONRoundTrip(t *testing.T) {
	msg := model.ContextMessage{
		Role: "assistant", Content: "x", ReasoningContent: "r", ReasoningPresent: true,
		ToolCalls: []model.ContextToolCall{{ID: "c1", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{}`}}},
	}
	raw, err := json.Marshal(msg)
	if err != nil {
		t.Fatal(err)
	}
	var back model.ContextMessage
	if err := json.Unmarshal(raw, &back); err != nil || back.Role != msg.Role || len(back.ToolCalls) != 1 || back.ToolCalls[0].Function.Name != "read" {
		t.Fatalf("context message round trip = %+v err %v", back, err)
	}
}
