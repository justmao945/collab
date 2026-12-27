package store

import (
	"database/sql"
	"encoding/json"
	"errors"

	"collab/node/internal/model"
)

const updateWorkerSQL = "UPDATE workers SET project_id=?, profile_id=?, profile_revision=?, profile_prompt=?, name=?, model_alias=?, model_name=?, effort=?, brief=?, status=?, current_activity=?, turn=?, updated_at=?, result=?, error=?, changed_paths=?, test_evidence=?, session_id=?, model_provider=?, model_id=?, context_window=?, started_at=?, finished_at=?, usage_json=? WHERE id=?"

// UpdateWorker persists public worker fields and appends worker.updated.
func (s *Store) UpdateWorker(rec *model.WorkerRecord) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.updateWorkerLocked(rec)
}

// StartWorker performs the queued->running transition conditionally and
// atomically persists the exact initial system/user messages and
// awaiting_model=1. It returns started=false without writing anything if
// cancellation/another terminal transition already moved the Worker out of
// queued.
func (s *Store) StartWorker(rec *model.WorkerRecord, initial []model.ContextMessage) (model.Event, bool, error) {
	if err := validateInitialWorkerMessages(initial); err != nil {
		return model.Event{}, false, err
	}
	rawInitial := make([][]byte, len(initial))
	totalBytes := 0
	for i, msg := range initial {
		raw, err := json.Marshal(msg)
		if err != nil {
			return model.Event{}, false, err
		}
		rawInitial[i] = raw
		totalBytes += len(raw)
	}
	if totalBytes > model.MaxPersistedWorkerContextBytes {
		return model.Event{}, false, ErrContextTooLarge
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	updatedAt := nowUTC()
	startedAt := rec.StartedAt
	if startedAt == "" {
		startedAt = updatedAt
	}
	activity := rec.CurrentActivity
	if activity == "" {
		activity = "Thinking"
	}
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, false, err
	}
	defer tx.Rollback()
	res, err := tx.Exec(`UPDATE workers SET status='running', current_activity=?, turn=1, error='', context_window=?, started_at=?, updated_at=? WHERE id=? AND status='queued'`,
		activity, rec.ContextWindow, startedAt, updatedAt, rec.ID)
	if err != nil {
		return model.Event{}, false, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return model.Event{}, false, nil
	}
	if _, err := tx.Exec(`INSERT INTO worker_contexts(worker_id, last_prompt_tokens, awaiting_model, updated_at) VALUES(?,0,1,?)`,
		rec.ID, updatedAt); err != nil {
		return model.Event{}, false, err
	}
	for i, raw := range rawInitial {
		if _, err := tx.Exec(`INSERT INTO worker_messages(worker_id, ordinal, message_json, created_at) VALUES(?,?,?,?)`,
			rec.ID, i, string(raw), updatedAt); err != nil {
			return model.Event{}, false, err
		}
	}
	rec.UpdatedAt = updatedAt
	rec.StartedAt = startedAt
	rec.Status = "running"
	rec.CurrentActivity = activity
	rec.Turn = 1
	rec.Error = ""
	ev, err := s.appendEventTx(tx, "worker.updated", rec.ID, rec.Worker)
	if err != nil {
		return model.Event{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, false, err
	}
	s.emit(ev)
	return ev, true, nil
}

// CancelQueuedWorker conditionally cancels a Worker that has not started.
// It returns applied=false when the Worker already left queued.
func (s *Store) CancelQueuedWorker(workerID string) (model.Worker, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Worker{}, false, err
	}
	defer tx.Rollback()
	rec, err := scanWorker(tx.QueryRow("SELECT "+workerCols+" FROM workers WHERE id = ?", workerID))
	if errors.Is(err, sql.ErrNoRows) {
		return model.Worker{}, false, ErrNotFound
	}
	if err != nil {
		return model.Worker{}, false, err
	}
	if rec.Status != "queued" {
		model.NormalizeWorker(&rec.Worker)
		return rec.Worker, false, nil
	}
	rec.Status = "cancelled"
	rec.CurrentActivity = ""
	rec.Result = ""
	rec.Error = ""
	rec.UpdatedAt = nowUTC()
	if _, err := tx.Exec(`UPDATE workers SET status='cancelled', current_activity='', result='', error='', updated_at=? WHERE id=? AND status='queued'`,
		rec.UpdatedAt, workerID); err != nil {
		return model.Worker{}, false, err
	}
	if err := cleanupWorkerContextTx(tx, workerID, false); err != nil {
		return model.Worker{}, false, err
	}
	ev, err := s.appendEventTx(tx, "worker.updated", workerID, rec.Worker)
	if err != nil {
		return model.Worker{}, false, err
	}
	if err := tx.Commit(); err != nil {
		return model.Worker{}, false, err
	}
	s.emit(ev)
	model.NormalizeWorker(&rec.Worker)
	return rec.Worker, true, nil
}

// CountActiveWorkers counts queued/running workers, optionally per project.
func (s *Store) CountActiveWorkers(projectID string) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var n int
	var err error
	if projectID == "" {
		err = s.db.QueryRow("SELECT COUNT(*) FROM workers WHERE status IN ('queued','running')").Scan(&n)
	} else {
		err = s.db.QueryRow("SELECT COUNT(*) FROM workers WHERE project_id = ? AND status IN ('queued','running')", projectID).Scan(&n)
	}
	return n, err
}
