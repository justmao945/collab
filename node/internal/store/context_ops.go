package store

import (
	"encoding/json"
	"fmt"

	"collab/node/internal/model"
)

func contextBytes(messages []model.ContextMessage) (int, error) {
	total := 0
	for _, msg := range messages {
		raw, err := json.Marshal(msg)
		if err != nil {
			return 0, err
		}
		total += len(raw)
		if total > model.MaxPersistedWorkerContextBytes {
			return 0, ErrContextTooLarge
		}
	}
	return total, nil
}

func appendMessageChecked(ctx *model.WorkerContext, msg model.ContextMessage) (int, error) {
	raw, err := json.Marshal(msg)
	if err != nil {
		return -1, err
	}
	total, err := contextBytes(ctx.Messages)
	if err != nil {
		return -1, err
	}
	if total+len(raw) > model.MaxPersistedWorkerContextBytes {
		return -1, ErrContextTooLarge
	}
	ordinal := len(ctx.Messages)
	ctx.Messages = append(ctx.Messages, msg)
	return ordinal, nil
}

func requireRunningStateLocked(s *Store, workerID string) (*taskState, error) {
	st := s.tasks[workerID]
	if st == nil {
		return nil, ErrNotFound
	}
	if st.rec.Status != "running" {
		return nil, ErrNotRunning
	}
	return st, nil
}

// CommitAssistantRound atomically appends the assistant message, measured
// usage/timing, pending tool ledger rows, and closes awaiting_model.
func (s *Store) CommitAssistantRound(workerID string, assistant model.ContextMessage, promptTokens, completionTokens, cacheHitTokens int, usageReported bool, generationMs int64) (model.WorkerRecord, int, error) {
	if err := validatePersistedAssistantMessage(assistant); err != nil {
		return model.WorkerRecord{}, -1, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st, err := requireRunningStateLocked(s, workerID)
	if err != nil {
		return model.WorkerRecord{}, -1, err
	}
	if st.context == nil {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if !st.context.AwaitingModel {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: assistant commit while awaiting_model=0", ErrContextState)
	}
	if len(st.context.ToolCalls) != 0 {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: assistant commit with existing ledger", ErrContextState)
	}
	ctx := copyContext(st.context)
	msg := assistant
	ordinal, err := appendMessageChecked(ctx, msg)
	if err != nil {
		return model.WorkerRecord{}, -1, err
	}
	ledger := make([]model.WorkerToolCall, 0, len(msg.ToolCalls))
	for i, call := range msg.ToolCalls {
		ledger = append(ledger, model.WorkerToolCall{
			AssistantOrdinal: ordinal, CallIndex: i, CallID: call.ID,
			ToolName: call.Function.Name, State: model.ToolCallPending, ResultOrdinal: -1,
		})
	}
	ctx.ToolCalls = ledger
	ctx.AwaitingModel = false
	if usageReported {
		if promptTokens < 0 {
			promptTokens = 0
		}
		ctx.LastPromptTokens = promptTokens
	}
	if ctx.LastPromptTokens < 0 {
		ctx.LastPromptTokens = 0
	}
	rec := copyWorkerRecord(st.rec)
	rec.UsageState.RecordRound(promptTokens, completionTokens, cacheHitTokens, usageReported, generationMs)
	rec.UpdatedAt = nowUTC()
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	msgs := []model.ContextMessage{msg}
	ops := []taskOp{
		{Op: "worker.put", Worker: &rec},
		{Op: "context.messages_append", Messages: &msgs},
		{Op: "context.header", Header: &contextHeader{AwaitingModel: false, LastPromptTokens: ctx.LastPromptTokens}},
		{Op: "tool_calls.put", ToolCalls: &ledger},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return model.WorkerRecord{}, -1, err
	}
	return copyWorkerRecord(st.rec), ordinal, nil
}

// MarkToolRunning durably records tool intent before execution.
func (s *Store) MarkToolRunning(workerID string, assistantOrdinal, callIndex int) (model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st, err := requireRunningStateLocked(s, workerID)
	if err != nil {
		return model.WorkerRecord{}, err
	}
	if st.context == nil {
		return model.WorkerRecord{}, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if st.context.AwaitingModel {
		return model.WorkerRecord{}, fmt.Errorf("%w: tool start while awaiting model", ErrContextState)
	}
	ledger := append([]model.WorkerToolCall{}, st.context.ToolCalls...)
	idx := -1
	for i := range ledger {
		if ledger[i].AssistantOrdinal == assistantOrdinal && ledger[i].CallIndex == callIndex {
			idx = i
			break
		}
	}
	if idx < 0 {
		return model.WorkerRecord{}, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
	}
	row := &ledger[idx]
	allowed := row.State == model.ToolCallPending || (row.State == model.ToolCallRunning && model.IsReadOnlyTool(row.ToolName))
	if !allowed {
		return model.WorkerRecord{}, fmt.Errorf("%w: tool %s state %s cannot run", ErrContextState, row.ToolName, row.State)
	}
	now := nowUTC()
	row.State = model.ToolCallRunning
	row.StartedAt = now
	row.Error = ""
	rec := copyWorkerRecord(st.rec)
	rec.CurrentActivity = "Running " + row.ToolName
	rec.UpdatedAt = now
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	ops := []taskOp{
		{Op: "tool_calls.put", ToolCalls: &ledger},
		{Op: "worker.put", Worker: &rec},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return model.WorkerRecord{}, err
	}
	return copyWorkerRecord(st.rec), nil
}

func mergeWorkerEffects(changedPaths, testEvidence []string, outcomePaths, outcomeEvidence []string) ([]string, []string) {
	outPaths := append([]string{}, changedPaths...)
	for _, p := range outcomePaths {
		if p == "" {
			continue
		}
		seen := false
		for _, existing := range outPaths {
			if existing == p {
				seen = true
				break
			}
		}
		if !seen {
			outPaths = append(outPaths, p)
		}
	}
	outEvidence := append([]string{}, testEvidence...)
	for _, item := range outcomeEvidence {
		if item == "" {
			continue
		}
		seen := false
		for _, existing := range outEvidence {
			if existing == item {
				seen = true
				break
			}
		}
		if !seen && len(outEvidence) < model.MaxWorkerTestEvidence {
			outEvidence = append(outEvidence, item)
		}
	}
	return outPaths, outEvidence
}

// CommitToolResult atomically appends the tool message, marks the ledger row
// done, merges effects, and updates activity.
func (s *Store) CommitToolResult(workerID string, assistantOrdinal, callIndex int, result model.ContextMessage, outcomePaths, outcomeEvidence []string) (model.WorkerRecord, int, error) {
	if result.Role != "tool" || result.ToolCallID == "" {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: malformed tool result message", ErrContextState)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st, err := requireRunningStateLocked(s, workerID)
	if err != nil {
		return model.WorkerRecord{}, -1, err
	}
	if st.context == nil {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if st.context.AwaitingModel {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: tool result while awaiting model", ErrContextState)
	}
	ctx := copyContext(st.context)
	idx := -1
	for i := range ctx.ToolCalls {
		if ctx.ToolCalls[i].AssistantOrdinal == assistantOrdinal && ctx.ToolCalls[i].CallIndex == callIndex {
			idx = i
			break
		}
	}
	if idx < 0 {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
	}
	row := &ctx.ToolCalls[idx]
	if row.State != model.ToolCallRunning || row.CallID != result.ToolCallID {
		return model.WorkerRecord{}, -1, fmt.Errorf("%w: tool result does not match running call", ErrContextState)
	}
	resultOrdinal, err := appendMessageChecked(ctx, result)
	if err != nil {
		return model.WorkerRecord{}, -1, err
	}
	now := nowUTC()
	row.State = model.ToolCallDone
	row.ResultOrdinal = resultOrdinal
	row.CompletedAt = now
	row.Error = ""
	ledger := ctx.ToolCalls
	rec := copyWorkerRecord(st.rec)
	rec.ChangedPaths, rec.TestEvidence = mergeWorkerEffects(rec.ChangedPaths, rec.TestEvidence, outcomePaths, outcomeEvidence)
	rec.CurrentActivity = "Thinking"
	rec.UpdatedAt = now
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	msgs := []model.ContextMessage{result}
	ops := []taskOp{
		{Op: "context.messages_append", Messages: &msgs},
		{Op: "tool_calls.put", ToolCalls: &ledger},
		{Op: "worker.put", Worker: &rec},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return model.WorkerRecord{}, -1, err
	}
	return copyWorkerRecord(st.rec), resultOrdinal, nil
}

// BeginNextRound atomically drains completed ledger rows, increments turn, and
// sets awaiting_model=1.
func (s *Store) BeginNextRound(workerID string) (model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st, err := requireRunningStateLocked(s, workerID)
	if err != nil {
		return model.WorkerRecord{}, err
	}
	if st.context == nil {
		return model.WorkerRecord{}, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if st.context.AwaitingModel {
		return model.WorkerRecord{}, fmt.Errorf("%w: next round while awaiting model", ErrContextState)
	}
	for _, row := range st.context.ToolCalls {
		if row.State != model.ToolCallDone {
			return model.WorkerRecord{}, fmt.Errorf("%w: unresolved tool ledger rows", ErrContextState)
		}
	}
	empty := []model.WorkerToolCall{}
	rec := copyWorkerRecord(st.rec)
	rec.Turn++
	rec.CurrentActivity = "Thinking"
	rec.UpdatedAt = nowUTC()
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	ops := []taskOp{
		{Op: "tool_calls.put", ToolCalls: &empty},
		{Op: "context.header", Header: &contextHeader{AwaitingModel: true, LastPromptTokens: st.context.LastPromptTokens}},
		{Op: "worker.put", Worker: &rec},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return model.WorkerRecord{}, err
	}
	return copyWorkerRecord(st.rec), nil
}
