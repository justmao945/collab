package store

import (
	"encoding/json"
	"time"

	"collab/server/internal/model"
)

const updateWorkerSQL = "UPDATE workers SET project_id=?, profile_id=?, profile_revision=?, profile_prompt=?, name=?, model_alias=?, model_name=?, effort=?, tool_policy=?, brief=?, status=?, current_activity=?, turn=?, updated_at=?, result=?, error=?, changed_paths=?, test_evidence=?, session_id=?, session_dir=?, model_provider=?, model_id=? WHERE id=?"

// UpdateWorker persists public worker fields and appends worker.updated.
func (s *Store) UpdateWorker(rec *model.WorkerRecord) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	model.NormalizeWorker(&rec.Worker)
	changed, _ := json.Marshal(rec.ChangedPaths)
	evidence, _ := json.Marshal(rec.TestEvidence)
	rec.UpdatedAt = nowUTC()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
	res, err := tx.Exec(updateWorkerSQL,
		rec.ProjectID, rec.ProfileID, rec.ProfileRevision, rec.ProfilePrompt,
		rec.Name, rec.ModelAlias, rec.ModelName, rec.Effort, rec.ToolPolicy, rec.Brief,
		rec.Status, rec.CurrentActivity, rec.Turn, rec.UpdatedAt, rec.Result, rec.Error,
		string(changed), string(evidence), rec.SessionID, rec.SessionDir, rec.Provider, rec.ModelID, rec.ID)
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

// ReconcileWorkers marks unfinished workers interrupted after a server restart.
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
		rec.Error = "server restarted while worker was active"
		rec.CurrentActivity = ""
		rec.UpdatedAt = nowUTCAt(t)
		if _, err := tx.Exec("UPDATE workers SET status=?, error=?, current_activity='', updated_at=? WHERE id=?", rec.Status, rec.Error, rec.UpdatedAt, rec.ID); err != nil {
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
