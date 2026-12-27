package store

import (
	"database/sql"
	"errors"
	"time"

	"collab/node/internal/model"
)

func workerStatusTx(tx *sql.Tx, workerID string) (string, error) {
	var status string
	err := tx.QueryRow(`SELECT status FROM workers WHERE id = ?`, workerID).Scan(&status)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}
	return status, err
}

func countContextRowsTx(tx *sql.Tx, workerID string) (int, error) {
	var count int
	err := tx.QueryRow(`SELECT
		(SELECT COUNT(*) FROM worker_contexts WHERE worker_id = ?) +
		(SELECT COUNT(*) FROM worker_messages WHERE worker_id = ?) +
		(SELECT COUNT(*) FROM worker_tool_calls WHERE worker_id = ?)`, workerID, workerID, workerID).Scan(&count)
	return count, err
}

func markWorkerRecoveryInterrupted(rec *model.WorkerRecord, reason string, t time.Time) {
	now := nowUTCAt(t)
	rec.Status = "interrupted"
	rec.Error = reason
	rec.CurrentActivity = ""
	rec.Result = ""
	rec.UpdatedAt = now
	if rec.StartedAt != "" {
		rec.FinishedAt = now
	}
}

// PlanWorkerRecovery reconciles queued and running Workers after a restart. It
// validates durable context before any Worker is launched and never synthesizes
// missing initial context.
//
//   - queued Workers without stray context stay queued for normal conditional
//     StartWorker execution.
//   - running Workers with pending/done/read-only-running tool state remain
//     running and resumable, with activity "Resuming".
//   - running Workers with an unknown or uncommitted non-idempotent tool, or
//     with missing/corrupt/inconsistent context, become terminal interrupted.
//   - idempotent/terminal Workers are never revived.
func (s *Store) PlanWorkerRecovery(t time.Time) ([]model.Worker, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.Query("SELECT " + workerCols + " FROM workers WHERE status IN ('queued','running') ORDER BY created_at ASC, id ASC")
	if err != nil {
		return nil, err
	}
	records := make([]model.WorkerRecord, 0)
	for rows.Next() {
		rec, err := scanWorker(rows)
		if err != nil {
			rows.Close()
			return nil, err
		}
		records = append(records, rec)
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	changed := make([]model.Worker, 0)
	events := make([]model.Event, 0)
	for i := range records {
		rec := records[i]
		if rec.Status == "queued" {
			count, err := countContextRowsTx(tx, rec.ID)
			if err != nil {
				return nil, err
			}
			if count == 0 {
				continue
			}
			markWorkerRecoveryInterrupted(&rec, model.WorkerContextInconsistentError, t)
			if _, err := tx.Exec(`DELETE FROM worker_tool_calls WHERE worker_id = ?`, rec.ID); err != nil {
				return nil, err
			}
			ev, err := s.updateWorkerRowTx(tx, &rec)
			if err != nil {
				return nil, err
			}
			events = append(events, ev)
			changed = append(changed, rec.Worker)
			continue
		}
		// rec.Status == "running"
		wc, err := readWorkerContext(tx, rec.ID)
		reason := ""
		if err != nil {
			if !errors.Is(err, ErrNotFound) && !errors.Is(err, ErrContextState) {
				return nil, err
			}
			reason = model.WorkerContextInconsistentError
		} else {
			for _, row := range wc.ToolCalls {
				if row.State == model.ToolCallUnknown {
					reason = model.UnknownToolError(row.ToolName)
					break
				}
				if row.State == model.ToolCallRunning && !model.IsReadOnlyTool(row.ToolName) {
					reason = model.UnknownToolError(row.ToolName)
					if _, err := tx.Exec(`UPDATE worker_tool_calls SET state = ?, error = ? WHERE worker_id = ? AND assistant_ordinal = ? AND call_index = ?`,
						model.ToolCallUnknown, reason, rec.ID, row.AssistantOrdinal, row.CallIndex); err != nil {
						return nil, err
					}
					break
				}
			}
			if reason == "" {
				if err := ValidateWorkerContext(rec, wc); err != nil {
					reason = model.WorkerContextInconsistentError
				}
			}
		}
		if reason != "" {
			markWorkerRecoveryInterrupted(&rec, reason, t)
			if reason == model.WorkerContextInconsistentError {
				if _, err := tx.Exec(`DELETE FROM worker_tool_calls WHERE worker_id = ?`, rec.ID); err != nil {
					return nil, err
				}
			}
			ev, err := s.updateWorkerRowTx(tx, &rec)
			if err != nil {
				return nil, err
			}
			events = append(events, ev)
			changed = append(changed, rec.Worker)
			continue
		}
		rec.CurrentActivity = "Resuming"
		rec.UpdatedAt = nowUTCAt(t)
		ev, err := s.updateWorkerRowTx(tx, &rec)
		if err != nil {
			return nil, err
		}
		events = append(events, ev)
		changed = append(changed, rec.Worker)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	for _, ev := range events {
		s.emit(ev)
	}
	return changed, nil
}

// ListRecoverableWorkers returns only queued/running Worker records. Terminal
// Workers are never returned and therefore never revived.
func (s *Store) ListRecoverableWorkers() ([]model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT " + workerCols + " FROM workers WHERE status IN ('queued','running') ORDER BY created_at ASC, id ASC")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]model.WorkerRecord, 0)
	for rows.Next() {
		rec, err := scanWorker(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}
