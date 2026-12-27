package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"collab/node/internal/model"
)

// AcceptWorkerSteer atomically records an accepted steer and its event. The
// Worker must still be running, which closes the race with terminal updates.
func (s *Store) AcceptWorkerSteer(requestID, workerID, message string) (model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerSteer{}, err
	}
	defer tx.Rollback()
	var status string
	if err := tx.QueryRow(`SELECT status FROM workers WHERE id = ?`, workerID).Scan(&status); err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return model.WorkerSteer{}, ErrNotFound
		}
		return model.WorkerSteer{}, err
	}
	if status != "running" {
		return model.WorkerSteer{}, ErrNotRunning
	}
	st := model.WorkerSteer{
		RequestID:  requestID,
		WorkerID:   workerID,
		Message:    message,
		AcceptedAt: nowUTC(),
	}
	if _, err := tx.Exec(`INSERT INTO worker_steers(request_id, worker_id, message, accepted_at, applied_at) VALUES(?,?,?,?,'')`,
		st.RequestID, st.WorkerID, st.Message, st.AcceptedAt); err != nil {
		return model.WorkerSteer{}, err
	}
	ev, err := s.appendEventTx(tx, "worker.steer_accepted", workerID, map[string]string{
		"requestId": requestID, "message": message,
	})
	if err != nil {
		return model.WorkerSteer{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.WorkerSteer{}, err
	}
	s.emit(ev)
	return st, nil
}

// AcceptWorkerSteerIdempotent records acceptance, its event, the current
// Worker response, and idempotency completion in one transaction.
func (s *Store) AcceptWorkerSteerIdempotent(requestID, workerID, message string) (model.Worker, []byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Worker{}, nil, err
	}
	defer tx.Rollback()
	rec, err := scanWorker(tx.QueryRow("SELECT "+workerCols+" FROM workers WHERE id = ?", workerID))
	if errors.Is(err, sql.ErrNoRows) {
		return model.Worker{}, nil, ErrNotFound
	}
	if err != nil {
		return model.Worker{}, nil, err
	}
	if rec.Status != "running" {
		return model.Worker{}, nil, ErrNotRunning
	}
	st := model.WorkerSteer{
		RequestID:  requestID,
		WorkerID:   workerID,
		Message:    message,
		AcceptedAt: nowUTC(),
	}
	if _, err := tx.Exec(`INSERT INTO worker_steers(request_id, worker_id, message, accepted_at, applied_at) VALUES(?,?,?,?,'')`,
		st.RequestID, st.WorkerID, st.Message, st.AcceptedAt); err != nil {
		return model.Worker{}, nil, err
	}
	ev, err := s.appendEventTx(tx, "worker.steer_accepted", workerID, map[string]string{
		"requestId": requestID, "message": message,
	})
	if err != nil {
		return model.Worker{}, nil, err
	}
	model.NormalizeWorker(&rec.Worker)
	response, err := json.Marshal(rec.Worker)
	if err != nil {
		return model.Worker{}, nil, err
	}
	if err := completeIdempotencyTx(tx, requestID, 200, response); err != nil {
		return model.Worker{}, nil, err
	}
	if err := tx.Commit(); err != nil {
		return model.Worker{}, nil, err
	}
	s.emit(ev)
	return rec.Worker, response, nil
}

// ApplyWorkerSteersWithContext atomically marks all pending steers applied in
// acceptance order, appends their user messages to the durable context, and
// emits worker.steer_applied events. It never applies to a non-running Worker.
func (s *Store) ApplyWorkerSteersWithContext(workerID string) ([]model.WorkerSteer, []model.Event, []model.ContextMessage, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, nil, nil, err
	}
	defer tx.Rollback()
	status, err := workerStatusTx(tx, workerID)
	if err != nil {
		return nil, nil, nil, err
	}
	if status != "running" {
		return nil, nil, nil, ErrNotRunning
	}
	var awaiting int
	err = tx.QueryRow(`SELECT awaiting_model FROM worker_contexts WHERE worker_id = ?`, workerID).Scan(&awaiting)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil, nil, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if err != nil {
		return nil, nil, nil, err
	}
	if awaiting != 0 {
		return nil, nil, nil, fmt.Errorf("%w: steer apply while awaiting model", ErrContextState)
	}
	rows, err := tx.Query(`SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers
		WHERE worker_id = ? AND applied_at = '' ORDER BY rowid ASC`, workerID)
	if err != nil {
		return nil, nil, nil, err
	}
	pending := make([]model.WorkerSteer, 0)
	for rows.Next() {
		var st model.WorkerSteer
		if err := rows.Scan(&st.RequestID, &st.WorkerID, &st.Message, &st.AcceptedAt, &st.AppliedAt); err != nil {
			rows.Close()
			return nil, nil, nil, err
		}
		pending = append(pending, st)
	}
	if err := rows.Close(); err != nil {
		return nil, nil, nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, nil, nil, err
	}
	if len(pending) == 0 {
		return nil, nil, nil, nil
	}
	now := nowUTC()
	steers := make([]model.WorkerSteer, 0, len(pending))
	events := make([]model.Event, 0, len(pending))
	messages := make([]model.ContextMessage, 0, len(pending))
	for _, st := range pending {
		st.AppliedAt = now
		if _, err := tx.Exec(`UPDATE worker_steers SET applied_at = ? WHERE request_id = ?`, now, st.RequestID); err != nil {
			return nil, nil, nil, err
		}
		msg := model.ContextMessage{Role: "user", Content: st.Message}
		if _, err := appendWorkerMessageTx(tx, workerID, msg, now); err != nil {
			return nil, nil, nil, err
		}
		ev, err := s.appendEventTx(tx, "worker.steer_applied", workerID, map[string]string{
			"requestId": st.RequestID, "message": st.Message,
		})
		if err != nil {
			return nil, nil, nil, err
		}
		steers = append(steers, st)
		messages = append(messages, msg)
		events = append(events, ev)
	}
	if _, err := tx.Exec(`UPDATE worker_contexts SET updated_at = ? WHERE worker_id = ?`, now, workerID); err != nil {
		return nil, nil, nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, nil, nil, err
	}
	for _, ev := range events {
		s.emit(ev)
	}
	return steers, events, messages, nil
}

// ListWorkerSteers returns steers for a worker in acceptance order.
func (s *Store) ListWorkerSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE worker_id = ? ORDER BY rowid ASC", workerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []model.WorkerSteer{}
	for rows.Next() {
		var st model.WorkerSteer
		if err := rows.Scan(&st.RequestID, &st.WorkerID, &st.Message, &st.AcceptedAt, &st.AppliedAt); err != nil {
			return nil, err
		}
		out = append(out, st)
	}
	return out, rows.Err()
}

// ListPendingSteers returns accepted but not yet applied steers for a worker.
func (s *Store) ListPendingSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE worker_id = ? AND applied_at = '' ORDER BY rowid ASC", workerID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []model.WorkerSteer{}
	for rows.Next() {
		var st model.WorkerSteer
		if err := rows.Scan(&st.RequestID, &st.WorkerID, &st.Message, &st.AcceptedAt, &st.AppliedAt); err != nil {
			return nil, err
		}
		out = append(out, st)
	}
	return out, rows.Err()
}
