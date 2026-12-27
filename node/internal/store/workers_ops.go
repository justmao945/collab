package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"time"

	"collab/node/internal/model"
)

const updateWorkerSQL = "UPDATE workers SET project_id=?, profile_id=?, profile_revision=?, profile_prompt=?, name=?, model_alias=?, model_name=?, effort=?, brief=?, status=?, current_activity=?, turn=?, updated_at=?, result=?, error=?, changed_paths=?, test_evidence=?, session_id=?, model_provider=?, model_id=?, context_window=?, started_at=?, finished_at=?, usage_json=? WHERE id=?"

// UpdateWorker persists public worker fields and appends worker.updated.
func (s *Store) UpdateWorker(rec *model.WorkerRecord) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	changed, _ := json.Marshal(rec.ChangedPaths)
	evidence, _ := json.Marshal(rec.TestEvidence)
	usage, _ := json.Marshal(rec.UsageState)
	rec.UpdatedAt = nowUTC()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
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
	ev, err := s.appendEventTx(tx, "worker.updated", rec.ID, rec.Worker)
	if err != nil {
		return model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, err
	}
	s.emit(ev)
	return ev, nil
}

// StartWorker performs the queued->running transition conditionally. It
// returns started=false without writing an event if cancellation/another
// terminal transition already moved the Worker out of queued.
func (s *Store) StartWorker(rec *model.WorkerRecord) (model.Event, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec.UpdatedAt = nowUTC()
	if rec.StartedAt == "" {
		rec.StartedAt = rec.UpdatedAt
	}
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, false, err
	}
	defer tx.Rollback()
	res, err := tx.Exec(`UPDATE workers SET status='running', current_activity=?, turn=?, error='', context_window=?, started_at=?, updated_at=? WHERE id=? AND status='queued'`,
		rec.CurrentActivity, rec.Turn, rec.ContextWindow, rec.StartedAt, rec.UpdatedAt, rec.ID)
	if err != nil {
		return model.Event{}, false, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return model.Event{}, false, nil
	}
	rec.Status = "running"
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

// ReconcileWorkers marks unfinished workers interrupted after a node restart.
func (s *Store) ReconcileWorkers(t time.Time) ([]model.Worker, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.Query("SELECT " + workerCols + " FROM workers WHERE status IN ('queued','running')")
	if err != nil {
		return nil, err
	}
	var changed []model.Worker
	for rows.Next() {
		rec, err := scanWorker(rows)
		if err != nil {
			rows.Close()
			return nil, err
		}
		rec.Status = "interrupted"
		rec.Error = "node restarted while worker was active"
		rec.CurrentActivity = ""
		rec.UpdatedAt = nowUTCAt(t)
		if rec.StartedAt != "" {
			rec.FinishedAt = rec.UpdatedAt
		}
		if _, err := tx.Exec("UPDATE workers SET status=?, error=?, current_activity='', finished_at=?, updated_at=? WHERE id=?", rec.Status, rec.Error, rec.FinishedAt, rec.UpdatedAt, rec.ID); err != nil {
			rows.Close()
			return nil, err
		}
		changed = append(changed, rec.Worker)
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return changed, nil
}
