package store

import (
	"database/sql"
	"errors"
	"fmt"

	"collab/node/internal/model"
)

func getWorkerTx(tx *sql.Tx, id string) (model.WorkerRecord, error) {
	rec, err := scanWorker(tx.QueryRow("SELECT "+workerCols+" FROM workers WHERE id = ?", id))
	if errors.Is(err, sql.ErrNoRows) {
		return rec, ErrNotFound
	}
	return rec, err
}

func requireRunningWorkerTx(tx *sql.Tx, workerID string) (model.WorkerRecord, error) {
	rec, err := getWorkerTx(tx, workerID)
	if err != nil {
		return rec, err
	}
	if rec.Status != "running" {
		return rec, ErrNotRunning
	}
	return rec, nil
}

func validatePersistedAssistantMessage(msg model.ContextMessage) error {
	if msg.Role != "assistant" {
		return fmt.Errorf("%w: provider message is not assistant", ErrContextState)
	}
	seen := make(map[string]bool, len(msg.ToolCalls))
	for _, call := range msg.ToolCalls {
		if call.ID == "" || call.Function.Name == "" || call.Function.Arguments == "" {
			return fmt.Errorf("%w: assistant tool call is malformed", ErrContextState)
		}
		if seen[call.ID] {
			return fmt.Errorf("%w: duplicate assistant tool call id", ErrContextState)
		}
		seen[call.ID] = true
	}
	return nil
}

// CommitAssistantRound atomically appends one provider assistant response,
// updates real usage/timing and last_prompt_tokens, inserts pending ledger rows
// for its tool calls, and closes awaiting_model. It runs before any tool
// execution; provider replay after a crash may rebill the request but tool
// side effects are gated by the ledger.
func (s *Store) CommitAssistantRound(workerID string, assistant model.ContextMessage, promptTokens, completionTokens, cacheHitTokens int, usageReported bool, generationMs int64) (model.WorkerRecord, model.Event, int, error) {
	if err := validatePersistedAssistantMessage(assistant); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	defer tx.Rollback()
	rec, err := requireRunningWorkerTx(tx, workerID)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	var awaiting, lastPrompt int
	err = tx.QueryRow(`SELECT awaiting_model, last_prompt_tokens FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting, &lastPrompt)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if awaiting != 1 {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: assistant commit while awaiting_model=0", ErrContextState)
	}
	var ledgerCount int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM worker_tool_calls WHERE worker_id = ?`, workerID).Scan(&ledgerCount); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if ledgerCount != 0 {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: assistant commit with existing ledger", ErrContextState)
	}
	now := nowUTC()
	ordinal, err := appendWorkerMessageTx(tx, workerID, assistant, now)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	for i, call := range assistant.ToolCalls {
		if _, err := tx.Exec(`INSERT INTO worker_tool_calls(worker_id, assistant_ordinal, call_index, call_id, tool_name, state)
			VALUES(?,?,?,?,?,?)`, workerID, ordinal, i, call.ID, call.Function.Name, model.ToolCallPending); err != nil {
			return model.WorkerRecord{}, model.Event{}, -1, err
		}
	}
	if usageReported {
		if promptTokens < 0 {
			promptTokens = 0
		}
		lastPrompt = promptTokens
	}
	if lastPrompt < 0 {
		lastPrompt = 0
	}
	if _, err := tx.Exec(`UPDATE worker_contexts SET awaiting_model = 0, last_prompt_tokens = ?, updated_at = ? WHERE worker_id = ?`,
		lastPrompt, now, workerID); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	rec.UsageState.RecordRound(promptTokens, completionTokens, cacheHitTokens, usageReported, generationMs)
	rec.UpdatedAt = now
	ev, err := s.updateWorkerRowTx(tx, &rec)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if err := tx.Commit(); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	s.emit(ev)
	return rec, ev, ordinal, nil
}

// MarkToolRunning records the durable intent to execute one ledger call before
// the tool starts. Pending calls and interrupted read-only running calls may
// become running; interrupted mutating calls are never replayed.
func (s *Store) MarkToolRunning(workerID string, assistantOrdinal, callIndex int) (model.WorkerRecord, model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	defer tx.Rollback()
	rec, err := requireRunningWorkerTx(tx, workerID)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	var awaiting int
	err = tx.QueryRow(`SELECT awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	if awaiting != 0 {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: tool start while awaiting model", ErrContextState)
	}
	var toolName, state string
	err = tx.QueryRow(`SELECT tool_name, state FROM worker_tool_calls WHERE worker_id = ? AND assistant_ordinal = ? AND call_index = ?`,
		workerID, assistantOrdinal, callIndex).Scan(&toolName, &state)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	allowed := state == model.ToolCallPending || (state == model.ToolCallRunning && model.IsReadOnlyTool(toolName))
	if !allowed {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: tool %s state %s cannot run", ErrContextState, toolName, state)
	}
	now := nowUTC()
	if _, err := tx.Exec(`UPDATE worker_tool_calls SET state = ?, started_at = ?, error = '' WHERE worker_id = ? AND assistant_ordinal = ? AND call_index = ?`,
		model.ToolCallRunning, now, workerID, assistantOrdinal, callIndex); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	rec.CurrentActivity = "Running " + toolName
	rec.UpdatedAt = now
	ev, err := s.updateWorkerRowTx(tx, &rec)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	s.emit(ev)
	return rec, ev, nil
}

func mergeWorkerEffects(changedPaths, testEvidence []string, outcomePaths, outcomeEvidence []string) ([]string, []string) {
	for _, p := range outcomePaths {
		if p == "" {
			continue
		}
		seen := false
		for _, existing := range changedPaths {
			if existing == p {
				seen = true
				break
			}
		}
		if !seen {
			changedPaths = append(changedPaths, p)
		}
	}
	for _, item := range outcomeEvidence {
		if item == "" {
			continue
		}
		seen := false
		for _, existing := range testEvidence {
			if existing == item {
				seen = true
				break
			}
		}
		if !seen && len(testEvidence) < model.MaxWorkerTestEvidence {
			testEvidence = append(testEvidence, item)
		}
	}
	return changedPaths, testEvidence
}

// CommitToolResult atomically appends the tool result message, marks the
// ledger row done, updates changedPaths/testEvidence/activity and emits the
// Worker event before the runtime advances to the next tool.
func (s *Store) CommitToolResult(workerID string, assistantOrdinal, callIndex int, result model.ContextMessage, outcomePaths, outcomeEvidence []string) (model.WorkerRecord, model.Event, int, error) {
	if result.Role != "tool" || result.ToolCallID == "" {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: malformed tool result message", ErrContextState)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	defer tx.Rollback()
	rec, err := requireRunningWorkerTx(tx, workerID)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	var awaiting int
	err = tx.QueryRow(`SELECT awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if awaiting != 0 {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: tool result while awaiting model", ErrContextState)
	}
	var callID, toolName, state string
	err = tx.QueryRow(`SELECT call_id, tool_name, state FROM worker_tool_calls WHERE worker_id = ? AND assistant_ordinal = ? AND call_index = ?`,
		workerID, assistantOrdinal, callIndex).Scan(&callID, &toolName, &state)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: tool ledger row not found", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if state != model.ToolCallRunning || callID != result.ToolCallID {
		return model.WorkerRecord{}, model.Event{}, -1, fmt.Errorf("%w: tool result does not match running call", ErrContextState)
	}
	now := nowUTC()
	resultOrdinal, err := appendWorkerMessageTx(tx, workerID, result, now)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if _, err := tx.Exec(`UPDATE worker_tool_calls SET state = ?, result_ordinal = ?, completed_at = ?, error = ''
		WHERE worker_id = ? AND assistant_ordinal = ? AND call_index = ?`,
		model.ToolCallDone, resultOrdinal, now, workerID, assistantOrdinal, callIndex); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	rec.ChangedPaths, rec.TestEvidence = mergeWorkerEffects(rec.ChangedPaths, rec.TestEvidence, outcomePaths, outcomeEvidence)
	rec.CurrentActivity = "Thinking"
	rec.UpdatedAt = now
	ev, err := s.updateWorkerRowTx(tx, &rec)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	if err := tx.Commit(); err != nil {
		return model.WorkerRecord{}, model.Event{}, -1, err
	}
	s.emit(ev)
	return rec, ev, resultOrdinal, nil
}

// BeginNextRound atomically opens the next model round. It requires no active
// tool ledger and awaiting_model=0, drains completed ledger rows, increments
// turn once, and sets awaiting_model=1.
func (s *Store) BeginNextRound(workerID string) (model.WorkerRecord, model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	defer tx.Rollback()
	rec, err := requireRunningWorkerTx(tx, workerID)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	var awaiting int
	err = tx.QueryRow(`SELECT awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	if awaiting != 0 {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: next round while awaiting model", ErrContextState)
	}
	var activeLedger int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM worker_tool_calls WHERE worker_id = ? AND state <> ?`,
		workerID, model.ToolCallDone).Scan(&activeLedger); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	if activeLedger != 0 {
		return model.WorkerRecord{}, model.Event{}, fmt.Errorf("%w: unresolved tool ledger rows", ErrContextState)
	}
	if _, err := tx.Exec(`DELETE FROM worker_tool_calls WHERE worker_id = ?`, workerID); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	now := nowUTC()
	if _, err := tx.Exec(`UPDATE worker_contexts SET awaiting_model = 1, updated_at = ? WHERE worker_id = ?`, now, workerID); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	rec.Turn++
	rec.CurrentActivity = "Thinking"
	rec.UpdatedAt = now
	ev, err := s.updateWorkerRowTx(tx, &rec)
	if err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.WorkerRecord{}, model.Event{}, err
	}
	s.emit(ev)
	return rec, ev, nil
}
