package store

import (
	"database/sql"
	"encoding/json"
	"errors"

	"collab/server/internal/model"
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

// ApplyWorkerSteers marks the accepted steers applied and appends their events
// in one transaction, returning rows in the requested order.
func (s *Store) ApplyWorkerSteers(workerID string, requestIDs []string) ([]model.WorkerSteer, error) {
	if len(requestIDs) == 0 {
		return nil, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	steers := make([]model.WorkerSteer, 0, len(requestIDs))
	events := make([]model.Event, 0, len(requestIDs))
	for _, requestID := range requestIDs {
		var st model.WorkerSteer
		err := tx.QueryRow(`SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE request_id = ?`,
			requestID).Scan(&st.RequestID, &st.WorkerID, &st.Message, &st.AcceptedAt, &st.AppliedAt)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, ErrNotFound
		}
		if err != nil {
			return nil, err
		}
		if st.WorkerID != workerID {
			return nil, ErrNotFound
		}
		if st.AppliedAt == "" {
			st.AppliedAt = nowUTC()
			if _, err := tx.Exec(`UPDATE worker_steers SET applied_at = ? WHERE request_id = ?`, st.AppliedAt, requestID); err != nil {
				return nil, err
			}
			ev, err := s.appendEventTx(tx, "worker.steer_applied", workerID, map[string]string{
				"requestId": requestID, "message": st.Message,
			})
			if err != nil {
				return nil, err
			}
			events = append(events, ev)
		}
		steers = append(steers, st)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	for _, ev := range events {
		s.emit(ev)
	}
	return steers, nil
}

// ListWorkerSteers returns steers for a worker in acceptance order.
func (s *Store) ListWorkerSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE worker_id = ? ORDER BY accepted_at ASC, rowid ASC", workerID)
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
	rows, err := s.db.Query("SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE worker_id = ? AND applied_at = '' ORDER BY accepted_at ASC, rowid ASC", workerID)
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
