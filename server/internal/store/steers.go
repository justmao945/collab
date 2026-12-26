package store

import (
	"database/sql"
	"errors"
	"time"

	"collab/server/internal/model"
)

// AddWorkerSteer records a native steer accepted by omp.
func (s *Store) AddWorkerSteer(requestID, workerID, message string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, err := s.db.Exec("INSERT INTO worker_steers(request_id, worker_id, message, accepted_at, applied_at) VALUES(?,?,?,?,'') ON CONFLICT(request_id) DO NOTHING",
		requestID, workerID, message, nowUTC())
	return err
}

// MarkWorkerSteerApplied records when the steering user message was observed.
func (s *Store) MarkWorkerSteerApplied(requestID string) (model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.WorkerSteer{}, err
	}
	defer tx.Rollback()
	var st model.WorkerSteer
	err = tx.QueryRow("SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers WHERE request_id = ?", requestID).
		Scan(&st.RequestID, &st.WorkerID, &st.Message, &st.AcceptedAt, &st.AppliedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return st, ErrNotFound
	}
	if err != nil {
		return st, err
	}
	if st.AppliedAt == "" {
		st.AppliedAt = nowUTC()
		if _, err := tx.Exec("UPDATE worker_steers SET applied_at = ? WHERE request_id = ?", st.AppliedAt, requestID); err != nil {
			return st, err
		}
	}
	if err := tx.Commit(); err != nil {
		return st, err
	}
	return st, nil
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

var _ = time.Second
