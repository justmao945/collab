package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"collab/node/internal/model"
)

type contextQueryer interface {
	Query(query string, args ...any) (*sql.Rows, error)
	QueryRow(query string, args ...any) *sql.Row
}

func validateInitialWorkerMessages(messages []model.ContextMessage) error {
	if len(messages) != 2 || messages[0].Role != "system" || messages[1].Role != "user" {
		return fmt.Errorf("%w: initial context must be system then user", ErrContextState)
	}
	if messages[0].Content == "" || len(messages[0].ToolCalls) > 0 || len(messages[1].ToolCalls) > 0 {
		return fmt.Errorf("%w: initial context is malformed", ErrContextState)
	}
	return nil
}

func readWorkerContext(q contextQueryer, workerID string) (model.WorkerContext, error) {
	var wc model.WorkerContext
	var awaiting int
	err := q.QueryRow(`SELECT last_prompt_tokens, awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).
		Scan(&wc.LastPromptTokens, &awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return wc, ErrNotFound
	}
	if err != nil {
		return wc, err
	}
	if awaiting != 0 && awaiting != 1 {
		return wc, fmt.Errorf("%w: invalid awaiting_model", ErrContextState)
	}
	wc.AwaitingModel = awaiting == 1
	rows, err := q.Query(`SELECT ordinal, message_json FROM worker_messages WHERE worker_id = ? ORDER BY ordinal ASC`, workerID)
	if err != nil {
		return wc, err
	}
	expected := 0
	for rows.Next() {
		var ordinal int
		var raw string
		if err := rows.Scan(&ordinal, &raw); err != nil {
			rows.Close()
			return wc, err
		}
		if ordinal != expected {
			rows.Close()
			return wc, fmt.Errorf("%w: message ordinal gap", ErrContextState)
		}
		var msg model.ContextMessage
		if err := json.Unmarshal([]byte(raw), &msg); err != nil {
			rows.Close()
			return wc, fmt.Errorf("%w: decode message %d: %v", ErrContextState, ordinal, err)
		}
		wc.Messages = append(wc.Messages, msg)
		expected++
	}
	if err := rows.Close(); err != nil {
		return wc, err
	}
	if err := rows.Err(); err != nil {
		return wc, err
	}
	rows, err = q.Query(`SELECT assistant_ordinal, call_index, call_id, tool_name, state, result_ordinal, started_at, completed_at, error
		FROM worker_tool_calls WHERE worker_id = ? ORDER BY assistant_ordinal ASC, call_index ASC`, workerID)
	if err != nil {
		return wc, err
	}
	defer rows.Close()
	for rows.Next() {
		var call model.WorkerToolCall
		if err := rows.Scan(&call.AssistantOrdinal, &call.CallIndex, &call.CallID, &call.ToolName, &call.State,
			&call.ResultOrdinal, &call.StartedAt, &call.CompletedAt, &call.Error); err != nil {
			return wc, err
		}
		wc.ToolCalls = append(wc.ToolCalls, call)
	}
	return wc, rows.Err()
}

func validateCompletedContextHistory(messages []model.ContextMessage) error {
	open := make(map[string]bool)
	for i, m := range messages {
		switch m.Role {
		case "system":
			if i != 0 {
				return fmt.Errorf("%w: system message after context start", ErrContextState)
			}
		case "assistant":
			if len(open) > 0 {
				return fmt.Errorf("%w: assistant before tool results", ErrContextState)
			}
			seen := make(map[string]bool, len(m.ToolCalls))
			for _, call := range m.ToolCalls {
				if call.ID == "" || call.Function.Name == "" || seen[call.ID] {
					return fmt.Errorf("%w: malformed historical tool call", ErrContextState)
				}
				seen[call.ID] = true
				open[call.ID] = true
			}
		case "tool":
			if m.ToolCallID == "" || !open[m.ToolCallID] {
				return fmt.Errorf("%w: tool result without matching call", ErrContextState)
			}
			delete(open, m.ToolCallID)
		case "user":
			if len(open) > 0 {
				return fmt.Errorf("%w: user before tool results", ErrContextState)
			}
		default:
			return fmt.Errorf("%w: invalid context role %q", ErrContextState, m.Role)
		}
	}
	if len(open) > 0 {
		return fmt.Errorf("%w: missing historical tool results", ErrContextState)
	}
	return nil
}

// ValidateWorkerContext verifies the persisted initial messages, completed
// historical tool batches, the active assistant tool-call batch and its result
// ledger, and the awaiting_model boundary invariant. It never synthesizes
// missing context or results.
func ValidateWorkerContext(rec model.WorkerRecord, wc model.WorkerContext) error {
	if len(wc.Messages) < 2 || wc.Messages[0].Role != "system" || wc.Messages[1].Role != "user" || wc.Messages[0].Content == "" {
		return fmt.Errorf("%w: initial context is missing", ErrContextState)
	}
	if wc.LastPromptTokens < 0 {
		return fmt.Errorf("%w: negative prompt token count", ErrContextState)
	}
	if wc.AwaitingModel {
		if len(wc.ToolCalls) != 0 {
			return fmt.Errorf("%w: ledger exists while awaiting model", ErrContextState)
		}
		if err := validateCompletedContextHistory(wc.Messages); err != nil {
			return err
		}
		last := wc.Messages[len(wc.Messages)-1].Role
		if last != "user" && last != "tool" {
			return fmt.Errorf("%w: awaiting model with trailing %s message", ErrContextState, last)
		}
		return nil
	}
	latest := -1
	for i := len(wc.Messages) - 1; i >= 0; i-- {
		if wc.Messages[i].Role == "assistant" {
			latest = i
			break
		}
	}
	if latest < 0 {
		return fmt.Errorf("%w: no assistant message", ErrContextState)
	}
	if err := validateCompletedContextHistory(wc.Messages[:latest]); err != nil {
		return err
	}
	msg := wc.Messages[latest]
	seenIDs := make(map[string]bool, len(msg.ToolCalls))
	for ci, call := range msg.ToolCalls {
		if call.ID == "" || call.Function.Name == "" || call.Function.Arguments == "" {
			return fmt.Errorf("%w: malformed tool call %d", ErrContextState, ci)
		}
		if seenIDs[call.ID] {
			return fmt.Errorf("%w: duplicate tool call id", ErrContextState)
		}
		seenIDs[call.ID] = true
	}
	if len(msg.ToolCalls) == 0 {
		if len(wc.ToolCalls) != 0 {
			return fmt.Errorf("%w: ledger exists without active tool calls", ErrContextState)
		}
		for i := latest + 1; i < len(wc.Messages); i++ {
			if wc.Messages[i].Role != "user" {
				return fmt.Errorf("%w: final assistant with trailing %s message", ErrContextState, wc.Messages[i].Role)
			}
		}
		if last := wc.Messages[len(wc.Messages)-1].Role; last != "assistant" && last != "user" {
			return fmt.Errorf("%w: final assistant with trailing %s message", ErrContextState, last)
		}
		return nil
	}
	byIndex := make(map[int]model.WorkerToolCall, len(msg.ToolCalls))
	resultOrdinals := make(map[int]bool, len(msg.ToolCalls))
	for _, row := range wc.ToolCalls {
		if row.AssistantOrdinal != latest {
			return fmt.Errorf("%w: ledger for non-latest assistant", ErrContextState)
		}
		if row.CallIndex < 0 || row.CallIndex >= len(msg.ToolCalls) {
			return fmt.Errorf("%w: ledger call index out of range", ErrContextState)
		}
		if _, dup := byIndex[row.CallIndex]; dup {
			return fmt.Errorf("%w: duplicate ledger row", ErrContextState)
		}
		call := msg.ToolCalls[row.CallIndex]
		if row.CallID != call.ID || row.ToolName != call.Function.Name {
			return fmt.Errorf("%w: ledger call mismatch", ErrContextState)
		}
		switch row.State {
		case model.ToolCallPending, model.ToolCallRunning, model.ToolCallUnknown:
			if row.ResultOrdinal != -1 {
				return fmt.Errorf("%w: unfinished tool has result ordinal", ErrContextState)
			}
		case model.ToolCallDone:
			if row.ResultOrdinal <= latest || row.ResultOrdinal >= len(wc.Messages) {
				return fmt.Errorf("%w: tool result ordinal out of range", ErrContextState)
			}
			result := wc.Messages[row.ResultOrdinal]
			if result.Role != "tool" || result.ToolCallID != row.CallID {
				return fmt.Errorf("%w: tool result message mismatch", ErrContextState)
			}
			if resultOrdinals[row.ResultOrdinal] {
				return fmt.Errorf("%w: duplicate tool result ordinal", ErrContextState)
			}
			resultOrdinals[row.ResultOrdinal] = true
		default:
			return fmt.Errorf("%w: invalid ledger state", ErrContextState)
		}
		byIndex[row.CallIndex] = row
	}
	if len(byIndex) != len(msg.ToolCalls) {
		return fmt.Errorf("%w: active tool ledger is incomplete", ErrContextState)
	}
	for i := latest + 1; i < len(wc.Messages); i++ {
		message := wc.Messages[i]
		switch message.Role {
		case "tool":
			if !resultOrdinals[i] {
				return fmt.Errorf("%w: tool result without done ledger row", ErrContextState)
			}
		case "user":
			// A steer applied at the tool boundary is a trailing user message
			// only after every active tool call has a durable done result.
			if len(resultOrdinals) != len(msg.ToolCalls) {
				return fmt.Errorf("%w: steer applied before all tool results", ErrContextState)
			}
			for j := i + 1; j < len(wc.Messages); j++ {
				if wc.Messages[j].Role != "user" {
					return fmt.Errorf("%w: tool batch interrupted by non-user message", ErrContextState)
				}
			}
		default:
			return fmt.Errorf("%w: unexpected %s message after active assistant", ErrContextState, message.Role)
		}
	}
	return nil
}

func nextMessageOrdinalTx(tx *sql.Tx, workerID string) (int, error) {
	var ordinal int
	err := tx.QueryRow(`SELECT COALESCE(MAX(ordinal), -1) + 1 FROM worker_messages WHERE worker_id = ?`, workerID).Scan(&ordinal)
	return ordinal, err
}

func workerMessageBytesTx(tx *sql.Tx, workerID string) (int, error) {
	var size int
	err := tx.QueryRow(`SELECT COALESCE(SUM(LENGTH(CAST(message_json AS BLOB))), 0) FROM worker_messages WHERE worker_id = ?`, workerID).Scan(&size)
	return size, err
}

func appendWorkerMessageTx(tx *sql.Tx, workerID string, msg model.ContextMessage, createdAt string) (int, error) {
	raw, err := json.Marshal(msg)
	if err != nil {
		return -1, err
	}
	size, err := workerMessageBytesTx(tx, workerID)
	if err != nil {
		return -1, err
	}
	if size+len(raw) > model.MaxPersistedWorkerContextBytes {
		return -1, ErrContextTooLarge
	}
	ordinal, err := nextMessageOrdinalTx(tx, workerID)
	if err != nil {
		return -1, err
	}
	if _, err := tx.Exec(`INSERT INTO worker_messages(worker_id, ordinal, message_json, created_at) VALUES(?,?,?,?)`,
		workerID, ordinal, string(raw), createdAt); err != nil {
		return -1, err
	}
	return ordinal, nil
}

func isTerminalWorkerStatus(status string) bool {
	switch status {
	case "idle", "failed", "interrupted", "cancelled", "dead":
		return true
	default:
		return false
	}
}

func cleanupWorkerContextTx(tx *sql.Tx, workerID string, preserveUnknown bool) error {
	if preserveUnknown {
		if _, err := tx.Exec(`DELETE FROM worker_tool_calls WHERE worker_id = ? AND state <> ?`, workerID, model.ToolCallUnknown); err != nil {
			return err
		}
	} else if _, err := tx.Exec(`DELETE FROM worker_tool_calls WHERE worker_id = ?`, workerID); err != nil {
		return err
	}
	if _, err := tx.Exec(`DELETE FROM worker_messages WHERE worker_id = ?`, workerID); err != nil {
		return err
	}
	_, err := tx.Exec(`DELETE FROM worker_contexts WHERE worker_id = ?`, workerID)
	return err
}

func (s *Store) updateWorkerLocked(rec *model.WorkerRecord) (model.Event, error) {
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
	rec.UpdatedAt = nowUTC()
	ev, err := s.updateWorkerRowTx(tx, rec)
	if err != nil {
		return model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, err
	}
	s.emit(ev)
	return ev, nil
}

func (s *Store) updateWorkerRowTx(tx *sql.Tx, rec *model.WorkerRecord) (model.Event, error) {
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	changed, _ := json.Marshal(rec.ChangedPaths)
	evidence, _ := json.Marshal(rec.TestEvidence)
	usage, _ := json.Marshal(rec.UsageState)
	res, err := tx.Exec(updateWorkerSQL,
		rec.ProjectID, rec.ProfileID, rec.ProfileRevision, rec.ProfilePrompt,
		rec.Name, rec.ModelAlias, rec.ModelName, rec.Effort, rec.Brief,
		rec.Status, rec.CurrentActivity, rec.Turn, rec.UpdatedAt, rec.Result, rec.Error,
		string(changed), string(evidence), rec.SessionID, rec.Provider, rec.ModelID,
		rec.ContextWindow, rec.StartedAt, rec.FinishedAt, string(usage), rec.ID)
	if err != nil {
		return model.Event{}, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return model.Event{}, ErrNotFound
	}
	if isTerminalWorkerStatus(rec.Status) {
		if err := cleanupWorkerContextTx(tx, rec.ID, rec.Status == "interrupted"); err != nil {
			return model.Event{}, err
		}
	}
	return s.appendEventTx(tx, "worker.updated", rec.ID, rec.Worker)
}

// GetWorkerContext loads the internal durable context and tool ledger for a
// Worker. It is not part of the public API.
func (s *Store) GetWorkerContext(workerID string) (model.WorkerContext, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return readWorkerContext(s.db, workerID)
}

func (s *Store) ReplaceWorkerContext(workerID string, messages []model.ContextMessage, lastPromptTokens int) error {
	if err := ValidateWorkerContext(model.WorkerRecord{Worker: model.Worker{ID: workerID}}, model.WorkerContext{
		Messages: messages, AwaitingModel: true,
	}); err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var status string
	err = tx.QueryRow(`SELECT status FROM workers WHERE id = ?`, workerID).Scan(&status)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	if status != "running" {
		return ErrNotRunning
	}
	var awaiting int
	err = tx.QueryRow(`SELECT awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return err
	}
	if awaiting != 1 {
		return fmt.Errorf("%w: context replacement outside model boundary", ErrContextState)
	}
	var ledgerCount int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM worker_tool_calls WHERE worker_id = ?`, workerID).Scan(&ledgerCount); err != nil {
		return err
	}
	if ledgerCount != 0 {
		return fmt.Errorf("%w: active tool ledger blocks context replacement", ErrContextState)
	}
	rawMessages := make([][]byte, len(messages))
	total := 0
	for i, msg := range messages {
		raw, err := json.Marshal(msg)
		if err != nil {
			return err
		}
		rawMessages[i] = raw
		total += len(raw)
	}
	if total > model.MaxPersistedWorkerContextBytes {
		return ErrContextTooLarge
	}
	now := nowUTC()
	if _, err := tx.Exec(`DELETE FROM worker_messages WHERE worker_id = ?`, workerID); err != nil {
		return err
	}
	for i, raw := range rawMessages {
		if _, err := tx.Exec(`INSERT INTO worker_messages(worker_id, ordinal, message_json, created_at) VALUES(?,?,?,?)`,
			workerID, i, string(raw), now); err != nil {
			return err
		}
	}
	if lastPromptTokens < 0 {
		lastPromptTokens = 0
	}
	if _, err := tx.Exec(`UPDATE worker_contexts SET last_prompt_tokens = ?, updated_at = ? WHERE worker_id = ?`,
		lastPromptTokens, now, workerID); err != nil {
		return err
	}
	return tx.Commit()
}
