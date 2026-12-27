package store

import (
	"encoding/json"
	"errors"
	"strings"
	"testing"
	"time"

	"collab/node/internal/model"
)

func queuedWorkerRecord(id string) model.WorkerRecord {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	return model.WorkerRecord{
		Worker: model.Worker{
			ID: id, ProjectID: "p1", ProfileID: "profile", ProfileRevision: 1,
			Name: "Worker", ModelAlias: "m1", ModelName: "Model", Effort: "high",
			Brief: "brief", Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProfilePrompt: "prompt", SessionID: "session-" + id,
		Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
}

func initialContextForTest() []model.ContextMessage {
	return []model.ContextMessage{
		{Role: "system", Content: "system prompt"},
		{Role: "user", Content: "brief"},
	}
}

func startContextWorker(t *testing.T, st *Store, id string) model.WorkerRecord {
	t.Helper()
	rec := queuedWorkerRecord(id)
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatalf("create worker: %v", err)
	}
	if _, started, err := st.StartWorker(&rec, initialContextForTest()); err != nil || !started {
		t.Fatalf("start worker = started %v err %v", started, err)
	}
	return rec
}

func rawWorkerRowCount(t *testing.T, st *Store, table, workerID string) int {
	t.Helper()
	st.mu.Lock()
	defer st.mu.Unlock()
	var n int
	if err := st.db.QueryRow(`SELECT COUNT(*) FROM `+table+` WHERE worker_id = ?`, workerID).Scan(&n); err != nil {
		t.Fatalf("count %s: %v", table, err)
	}
	return n
}

func rawLedgerStates(t *testing.T, st *Store, workerID string) []string {
	t.Helper()
	st.mu.Lock()
	defer st.mu.Unlock()
	rows, err := st.db.Query(`SELECT state FROM worker_tool_calls WHERE worker_id = ? ORDER BY assistant_ordinal, call_index`, workerID)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var states []string
	for rows.Next() {
		var state string
		if err := rows.Scan(&state); err != nil {
			t.Fatal(err)
		}
		states = append(states, state)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return states
}

func TestStartWorkerPersistsInitialContextAtomically(t *testing.T) {
	st := openTestStore(t, 100)
	var events []model.Event
	st.SetEventSink(func(ev model.Event) { events = append(events, ev) })
	rec := queuedWorkerRecord("w-start")
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	initial := []model.ContextMessage{
		{Role: "system", Content: "system with prompt"},
		{Role: "user", Content: "exact brief"},
	}
	ev, started, err := st.StartWorker(&rec, initial)
	if err != nil || !started || ev.Type != "worker.updated" {
		t.Fatalf("StartWorker = started %v event %+v err %v", started, ev, err)
	}
	if rec.Status != "running" || rec.Turn != 1 || rec.CurrentActivity != "Thinking" {
		t.Fatalf("started rec = %+v", rec.Worker)
	}
	wc, err := st.GetWorkerContext("w-start")
	if err != nil || !wc.AwaitingModel || wc.LastPromptTokens != 0 || len(wc.Messages) != 2 || len(wc.ToolCalls) != 0 {
		t.Fatalf("initial context = %+v err %v", wc, err)
	}
	if wc.Messages[0].Role != "system" || wc.Messages[0].Content != "system with prompt" ||
		wc.Messages[1].Role != "user" || wc.Messages[1].Content != "exact brief" {
		t.Fatalf("initial messages = %+v", wc.Messages)
	}
	if rawWorkerRowCount(t, st, "worker_contexts", "w-start") != 1 ||
		rawWorkerRowCount(t, st, "worker_messages", "w-start") != 2 ||
		rawWorkerRowCount(t, st, "worker_tool_calls", "w-start") != 0 {
		t.Fatalf("raw context counts are wrong")
	}
	if len(events) == 0 || events[len(events)-1].Type != "worker.updated" {
		t.Fatalf("events = %+v", events)
	}

	unstarted := queuedWorkerRecord("w-invalid")
	if _, err := st.CreateWorker(&unstarted); err != nil {
		t.Fatal(err)
	}
	if _, started, err := st.StartWorker(&unstarted, []model.ContextMessage{{Role: "user", Content: "wrong"}}); !errors.Is(err, ErrContextState) || started {
		t.Fatalf("invalid initial StartWorker = started %v err %v", started, err)
	}
	got, err := st.GetWorker("w-invalid")
	if err != nil || got.Status != "queued" || got.Turn != 0 {
		t.Fatalf("invalid start mutated worker: %+v err %v", got.Worker, err)
	}
	if rawWorkerRowCount(t, st, "worker_contexts", "w-invalid") != 0 || rawWorkerRowCount(t, st, "worker_messages", "w-invalid") != 0 {
		t.Fatalf("invalid start wrote context rows")
	}
}

func TestWorkerContextTransactionsLedgerUsageAndTerminalCleanup(t *testing.T) {
	st := openTestStore(t, 100)
	var events []model.Event
	st.SetEventSink(func(ev model.Event) { events = append(events, ev) })
	startContextWorker(t, st, "w-tx")
	assistant := model.ContextMessage{
		Role: "assistant",
		ToolCalls: []model.ContextToolCall{{
			ID: "c1", Type: "function", Function: model.ContextToolFunction{Name: "read", Arguments: `{"path":"a.txt"}`},
		}},
	}
	rec, ev, ordinal, err := st.CommitAssistantRound("w-tx", assistant, 100, 10, 5, true, 250)
	if err != nil || ordinal != 2 || ev.Type != "worker.updated" {
		t.Fatalf("CommitAssistantRound = rec=%+v event=%+v ordinal=%d err=%v", rec.Worker, ev, ordinal, err)
	}
	if rec.Turn != 1 || rec.Usage.Requests != 1 || rec.Usage.Input != 100 || rec.Usage.Output != 10 ||
		rec.Usage.Cache != 5 || rec.Usage.Context == nil || *rec.Usage.Context != 100 || rec.Usage.OutputRate == nil {
		t.Fatalf("committed usage = %+v", rec.Worker)
	}
	wc, err := st.GetWorkerContext("w-tx")
	if err != nil || wc.AwaitingModel || wc.LastPromptTokens != 100 || len(wc.Messages) != 3 || len(wc.ToolCalls) != 1 {
		t.Fatalf("after assistant = %+v err %v", wc, err)
	}
	if wc.ToolCalls[0].State != model.ToolCallPending || wc.ToolCalls[0].CallID != "c1" || wc.ToolCalls[0].ResultOrdinal != -1 {
		t.Fatalf("pending ledger = %+v", wc.ToolCalls[0])
	}
	if _, _, _, err := st.CommitAssistantRound("w-tx", assistant, 1, 1, 0, true, 1); !errors.Is(err, ErrContextState) {
		t.Fatalf("duplicate assistant commit err = %v", err)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if len(wc.Messages) != 3 || len(wc.ToolCalls) != 1 {
		t.Fatalf("duplicate assistant changed context: %+v", wc)
	}
	rec2, err := st.GetWorker("w-tx")
	if err != nil || rec2.Usage.Requests != 1 {
		t.Fatalf("duplicate assistant changed usage: %+v err %v", rec2.Worker, err)
	}
	if _, _, _, err := st.ApplyWorkerSteersWithContext("w-tx"); err != nil {
		t.Fatalf("noop steer apply err %v", err)
	}
	if _, _, err := st.MarkToolRunning("w-tx", 2, 0); err != nil {
		t.Fatalf("MarkToolRunning: %v", err)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if wc.ToolCalls[0].State != model.ToolCallRunning || wc.ToolCalls[0].StartedAt == "" {
		t.Fatalf("running ledger = %+v", wc.ToolCalls[0])
	}
	rec, _ = st.GetWorker("w-tx")
	if rec.CurrentActivity != "Running read" {
		t.Fatalf("running activity = %q", rec.CurrentActivity)
	}
	evidence := make([]string, 0, 25)
	for i := range 25 {
		evidence = append(evidence, "evidence-"+string(rune('a'+i)))
	}
	evidence = append(evidence, "evidence-a")
	result := model.ContextMessage{Role: "tool", ToolCallID: "c1", Content: "tool result"}
	rec, _, resultOrdinal, err := st.CommitToolResult("w-tx", 2, 0, result, []string{"a.txt", "a.txt", "b.txt"}, evidence)
	if err != nil || resultOrdinal != 3 {
		t.Fatalf("CommitToolResult = ordinal %d err %v", resultOrdinal, err)
	}
	if len(rec.ChangedPaths) != 2 || rec.ChangedPaths[0] != "a.txt" || rec.ChangedPaths[1] != "b.txt" ||
		len(rec.TestEvidence) != model.MaxWorkerTestEvidence || rec.CurrentActivity != "Thinking" {
		t.Fatalf("tool effects = %+v activity=%q", rec.Worker, rec.CurrentActivity)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if len(wc.Messages) != 4 || wc.Messages[3].Role != "tool" || wc.Messages[3].ToolCallID != "c1" ||
		wc.ToolCalls[0].State != model.ToolCallDone || wc.ToolCalls[0].ResultOrdinal != 3 {
		t.Fatalf("after tool result = %+v", wc)
	}
	lastEvent := events[len(events)-1]
	var eventData map[string]any
	if err := json.Unmarshal(lastEvent.Data, &eventData); err != nil {
		t.Fatal(err)
	}
	if lastEvent.Type != "worker.updated" || lastEvent.WorkerID != "w-tx" {
		t.Fatalf("tool event = %+v", lastEvent)
	}
	var paths []string
	rawPaths, _ := eventData["changedPaths"]
	for _, p := range rawPaths.([]any) {
		paths = append(paths, p.(string))
	}
	if len(paths) != 2 || paths[0] != "a.txt" {
		t.Fatalf("event changedPaths = %v", eventData)
	}
	if _, _, _, err := st.CommitToolResult("w-tx", 2, 0, result, nil, nil); !errors.Is(err, ErrContextState) {
		t.Fatalf("duplicate tool commit err = %v", err)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if len(wc.Messages) != 4 {
		t.Fatalf("duplicate tool result appended message: %+v", wc.Messages)
	}

	rec, ev, err = st.BeginNextRound("w-tx")
	if err != nil || rec.Turn != 2 || ev.Type != "worker.updated" {
		t.Fatalf("BeginNextRound = rec=%+v event=%+v err=%v", rec.Worker, ev, err)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if !wc.AwaitingModel || len(wc.ToolCalls) != 0 || wc.LastPromptTokens != 100 {
		t.Fatalf("after BeginNextRound = %+v", wc)
	}
	if rawWorkerRowCount(t, st, "worker_tool_calls", "w-tx") != 0 {
		t.Fatalf("completed ledger was not drained")
	}
	if _, _, err := st.BeginNextRound("w-tx"); !errors.Is(err, ErrContextState) {
		t.Fatalf("duplicate BeginNextRound err = %v", err)
	}

	replacement := []model.ContextMessage{
		{Role: "system", Content: "system prompt"},
		{Role: "user", Content: "[Context compacted]"},
		{Role: "user", Content: "extra"},
	}
	if err := st.ReplaceWorkerContext("w-tx", replacement, 42); err != nil {
		t.Fatalf("ReplaceWorkerContext: %v", err)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if !wc.AwaitingModel || wc.LastPromptTokens != 42 || len(wc.Messages) != 3 || wc.Messages[2].Content != "extra" {
		t.Fatalf("replaced context = %+v", wc)
	}
	rec, _, _, err = st.CommitAssistantRound("w-tx", model.ContextMessage{Role: "assistant", Content: "final"}, 0, 0, 0, false, 0)
	if err != nil {
		t.Fatalf("final assistant commit: %v", err)
	}
	if rec.Usage.Requests != 1 {
		t.Fatalf("unreported usage changed totals: %+v", rec.Worker)
	}
	wc, _ = st.GetWorkerContext("w-tx")
	if wc.AwaitingModel || wc.LastPromptTokens != 42 || len(wc.Messages) != 4 {
		t.Fatalf("after final commit = %+v", wc)
	}
	if err := st.ReplaceWorkerContext("w-tx", replacement, 1); !errors.Is(err, ErrContextState) {
		t.Fatalf("replace outside boundary err = %v", err)
	}
	rec.Status = "idle"
	rec.Result = "final"
	if _, err := st.UpdateWorker(&rec); err != nil {
		t.Fatalf("idle update: %v", err)
	}
	if _, err := st.GetWorkerContext("w-tx"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("terminal context err = %v", err)
	}
	if rawWorkerRowCount(t, st, "worker_contexts", "w-tx") != 0 ||
		rawWorkerRowCount(t, st, "worker_messages", "w-tx") != 0 ||
		rawWorkerRowCount(t, st, "worker_tool_calls", "w-tx") != 0 {
		t.Fatalf("terminal internal context rows were not cleaned")
	}
}

func TestWorkerContextHardCapAndRollback(t *testing.T) {
	st := openTestStore(t, 100)
	startContextWorker(t, st, "w-cap")
	huge := strings.Repeat("x", model.MaxPersistedWorkerContextBytes+1024)
	if err := st.ReplaceWorkerContext("w-cap", []model.ContextMessage{
		{Role: "system", Content: "system prompt"}, {Role: "user", Content: huge},
	}, 0); !errors.Is(err, ErrContextTooLarge) {
		t.Fatalf("huge replacement err = %v", err)
	}
	wc, err := st.GetWorkerContext("w-cap")
	if err != nil || !wc.AwaitingModel || len(wc.Messages) != 2 || wc.Messages[1].Content != "brief" {
		t.Fatalf("replacement failure mutated context: %+v err=%v", wc, err)
	}
	rec, _, _, err := st.CommitAssistantRound("w-cap", model.ContextMessage{Role: "assistant", Content: huge}, 100, 10, 0, true, 1)
	if !errors.Is(err, ErrContextTooLarge) || rec.ID != "" {
		t.Fatalf("huge assistant commit err = %v", err)
	}
	wc, err = st.GetWorkerContext("w-cap")
	if err != nil || !wc.AwaitingModel || len(wc.Messages) != 2 || len(wc.ToolCalls) != 0 {
		t.Fatalf("failed assistant commit mutated context: %+v err=%v", wc, err)
	}
	worker, err := st.GetWorker("w-cap")
	if err != nil || worker.Usage.Requests != 0 || worker.Usage.Input != 0 || worker.Status != "running" {
		t.Fatalf("failed assistant commit mutated worker: %+v err=%v", worker.Worker, err)
	}
	hugeInitial := queuedWorkerRecord("w-huge-start")
	if _, err := st.CreateWorker(&hugeInitial); err != nil {
		t.Fatal(err)
	}
	if _, started, err := st.StartWorker(&hugeInitial, []model.ContextMessage{
		{Role: "system", Content: "system prompt"}, {Role: "user", Content: huge},
	}); !errors.Is(err, ErrContextTooLarge) || started {
		t.Fatalf("huge StartWorker = started %v err %v", started, err)
	}
	if got, err := st.GetWorker("w-huge-start"); err != nil || got.Status != "queued" ||
		rawWorkerRowCount(t, st, "worker_contexts", "w-huge-start") != 0 {
		t.Fatalf("huge StartWorker mutated worker: %+v err=%v", got.Worker, err)
	}
}

func TestApplyWorkerSteersWithContextOrderingAndBoundaries(t *testing.T) {
	st := openTestStore(t, 100)
	var events []model.Event
	st.SetEventSink(func(ev model.Event) { events = append(events, ev) })
	startContextWorker(t, st, "w-steer")
	if _, _, _, err := st.CommitAssistantRound("w-steer", model.ContextMessage{Role: "assistant", Content: "ready"}, 1, 1, 0, true, 1); err != nil {
		t.Fatal(err)
	}
	for _, s := range []struct{ id, msg string }{{"s1", "first"}, {"s2", "second"}} {
		if _, err := st.AcceptWorkerSteer(s.id, "w-steer", s.msg); err != nil {
			t.Fatal(err)
		}
	}
	steers, steerEvents, messages, err := st.ApplyWorkerSteersWithContext("w-steer")
	if err != nil || len(steers) != 2 || len(steerEvents) != 2 || len(messages) != 2 {
		t.Fatalf("apply = steers %+v events %+v messages %+v err %v", steers, steerEvents, messages, err)
	}
	if steers[0].RequestID != "s1" || steers[1].RequestID != "s2" || steers[0].Message != "first" || steers[1].Message != "second" {
		t.Fatalf("steer order = %+v", steers)
	}
	if messages[0].Role != "user" || messages[0].Content != "first" || messages[1].Content != "second" {
		t.Fatalf("steer messages = %+v", messages)
	}
	if steers[0].AppliedAt == "" || steers[1].AppliedAt == "" || steerEvents[0].Type != "worker.steer_applied" || steerEvents[1].Type != "worker.steer_applied" {
		t.Fatalf("applied steers/events = %+v %+v", steers, steerEvents)
	}
	wc, _ := st.GetWorkerContext("w-steer")
	if len(wc.Messages) != 5 || wc.Messages[3].Content != "first" || wc.Messages[4].Content != "second" {
		t.Fatalf("context after apply = %+v", wc)
	}
	againSteers, againEvents, againMessages, err := st.ApplyWorkerSteersWithContext("w-steer")
	if err != nil || len(againSteers) != 0 || len(againEvents) != 0 || len(againMessages) != 0 {
		t.Fatalf("re-apply = %+v %+v %+v %v", againSteers, againEvents, againMessages, err)
	}

	// Steers accepted while a model round is open stay pending until the
	// boundary is reachable again.
	startContextWorker(t, st, "w-awaiting")
	if _, err := st.AcceptWorkerSteer("s-await", "w-awaiting", "waiting"); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := st.ApplyWorkerSteersWithContext("w-awaiting"); !errors.Is(err, ErrContextState) {
		t.Fatalf("apply while awaiting err = %v", err)
	}
	if pending, err := st.ListPendingSteers("w-awaiting"); err != nil || len(pending) != 1 || pending[0].AppliedAt != "" {
		t.Fatalf("pending after rejected apply = %+v err %v", pending, err)
	}
	if _, _, _, err := st.CommitAssistantRound("w-awaiting", model.ContextMessage{Role: "assistant", Content: "final"}, 0, 0, 0, false, 0); err != nil {
		t.Fatal(err)
	}
	applied, _, msgs, err := st.ApplyWorkerSteersWithContext("w-awaiting")
	if err != nil || len(applied) != 1 || len(msgs) != 1 || msgs[0].Content != "waiting" {
		t.Fatalf("apply at boundary = %+v %+v err %v", applied, msgs, err)
	}

	// Terminal Workers never apply pending steers or resurrect context.
	if _, err := st.AcceptWorkerSteer("s-late", "w-awaiting", "pending terminal"); err != nil {
		t.Fatal(err)
	}
	rec, _ := st.GetWorker("w-awaiting")
	rec.Status = "cancelled"
	if _, err := st.UpdateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := st.ApplyWorkerSteersWithContext("w-awaiting"); !errors.Is(err, ErrNotRunning) {
		t.Fatalf("terminal apply err = %v", err)
	}
	if rawWorkerRowCount(t, st, "worker_contexts", "w-awaiting") != 0 || rawWorkerRowCount(t, st, "worker_messages", "w-awaiting") != 0 {
		t.Fatalf("terminal apply created context rows")
	}
	steersAfter, _ := st.ListWorkerSteers("w-awaiting")
	for _, s := range steersAfter {
		if s.RequestID == "s-late" && s.AppliedAt != "" {
			t.Fatalf("terminal steer marked applied: %+v", s)
		}
	}
}
