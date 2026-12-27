package store

import (
	"fmt"

	"collab/node/internal/model"
)

// ReadToolResult is one completed call in a read-only tool segment. Results
// are committed in strictly ascending CallIndex order so the persisted and
// model-visible transcript keeps call-index order.
type ReadToolResult struct {
	CallIndex    int
	Result       model.ContextMessage
	ChangedPaths []string
	TestEvidence []string
}

// MarkReadToolCallsRunning atomically records durable running intent for all
// active calls in one contiguous read-only segment. Calls already running are
// interrupted reads being retried after recovery; their intent is re-recorded.
func (s *Store) MarkReadToolCallsRunning(workerID string, assistantOrdinal int, callIndexes []int) (model.WorkerRecord, error) {
	if len(callIndexes) == 0 {
		return model.WorkerRecord{}, fmt.Errorf("%w: no read tool calls to start", ErrContextState)
	}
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
	now := nowUTC()
	seen := make(map[int]bool, len(callIndexes))
	firstTool := ""
	for _, callIndex := range callIndexes {
		if callIndex < 0 || seen[callIndex] {
			return model.WorkerRecord{}, fmt.Errorf("%w: invalid or duplicate read call index %d", ErrContextState, callIndex)
		}
		seen[callIndex] = true
		row := findLedgerRow(ledger, assistantOrdinal, callIndex)
		if row == nil {
			return model.WorkerRecord{}, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
		}
		if !model.IsReadOnlyTool(row.ToolName) {
			return model.WorkerRecord{}, fmt.Errorf("%w: tool %s is not read-only", ErrContextState, row.ToolName)
		}
		if row.State != model.ToolCallPending && row.State != model.ToolCallRunning {
			return model.WorkerRecord{}, fmt.Errorf("%w: tool %s state %s cannot run", ErrContextState, row.ToolName, row.State)
		}
		if firstTool == "" {
			firstTool = row.ToolName
		}
		row.State = model.ToolCallRunning
		row.StartedAt = now
		row.Error = ""
	}
	rec := copyWorkerRecord(st.rec)
	rec.CurrentActivity = "Running " + firstTool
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

// CommitReadToolResults atomically appends all results for one read-only
// segment, completes each ledger row, merges effects, and updates activity.
// One task-file append is the segment's result checkpoint; a crash before it
// leaves only replay-safe read calls unresolved.
func (s *Store) CommitReadToolResults(workerID string, assistantOrdinal int, results []ReadToolResult) (model.WorkerRecord, []int, error) {
	if len(results) == 0 {
		return model.WorkerRecord{}, nil, fmt.Errorf("%w: no read tool results", ErrContextState)
	}
	for i, result := range results {
		if result.CallIndex < 0 {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: invalid read call index %d", ErrContextState, result.CallIndex)
		}
		if i > 0 && results[i-1].CallIndex >= result.CallIndex {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: read results are not in ascending call-index order", ErrContextState)
		}
		if result.Result.Role != "tool" || result.Result.ToolCallID == "" {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: malformed read tool result message", ErrContextState)
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st, err := requireRunningStateLocked(s, workerID)
	if err != nil {
		return model.WorkerRecord{}, nil, err
	}
	if st.context == nil {
		return model.WorkerRecord{}, nil, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if st.context.AwaitingModel {
		return model.WorkerRecord{}, nil, fmt.Errorf("%w: tool result while awaiting model", ErrContextState)
	}
	ledger := append([]model.WorkerToolCall{}, st.context.ToolCalls...)
	rows := make([]*model.WorkerToolCall, len(results))
	for i, result := range results {
		row := findLedgerRow(ledger, assistantOrdinal, result.CallIndex)
		if row == nil {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
		}
		if row.State != model.ToolCallRunning || row.CallID != result.Result.ToolCallID {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: tool result does not match running call", ErrContextState)
		}
		if !model.IsReadOnlyTool(row.ToolName) {
			return model.WorkerRecord{}, nil, fmt.Errorf("%w: tool %s is not read-only", ErrContextState, row.ToolName)
		}
		rows[i] = row
	}
	now := nowUTC()
	msgs := make([]model.ContextMessage, 0, len(results))
	ordinals := make([]int, 0, len(results))
	rec := copyWorkerRecord(st.rec)
	for i, result := range results {
		ordinal := len(st.context.Messages) + i
		msgs = append(msgs, result.Result)
		ordinals = append(ordinals, ordinal)
		row := rows[i]
		row.State = model.ToolCallDone
		row.ResultOrdinal = ordinal
		row.CompletedAt = now
		row.Error = ""
		rec.ChangedPaths, rec.TestEvidence = mergeWorkerEffects(
			rec.ChangedPaths, rec.TestEvidence, result.ChangedPaths, result.TestEvidence,
		)
	}
	rec.CurrentActivity = "Thinking"
	rec.UpdatedAt = now
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	ops := []taskOp{
		{Op: "context.messages_append", Messages: &msgs},
		{Op: "tool_calls.put", ToolCalls: &ledger},
		{Op: "worker.put", Worker: &rec},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return model.WorkerRecord{}, nil, err
	}
	return copyWorkerRecord(st.rec), ordinals, nil
}

func findLedgerRow(ledger []model.WorkerToolCall, assistantOrdinal, callIndex int) *model.WorkerToolCall {
	for i := range ledger {
		if ledger[i].AssistantOrdinal == assistantOrdinal && ledger[i].CallIndex == callIndex {
			return &ledger[i]
		}
	}
	return nil
}
