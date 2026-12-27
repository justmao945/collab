package store

import (
	"database/sql"
	"encoding/json"
	"errors"

	"collab/node/internal/model"
)

const workerCols = "id, project_id, profile_id, profile_revision, profile_prompt, name, model_alias, model_name, effort, brief, status, current_activity, turn, created_at, updated_at, result, error, changed_paths, test_evidence, session_id, model_provider, model_id, context_window, started_at, finished_at, usage_json"

type scanner interface {
	Scan(dest ...any) error
}

func scanWorker(sc scanner) (model.WorkerRecord, error) {
	var rec model.WorkerRecord
	var changed, evidence, usage string
	err := sc.Scan(
		&rec.ID, &rec.ProjectID, &rec.ProfileID, &rec.ProfileRevision, &rec.ProfilePrompt,
		&rec.Name, &rec.ModelAlias, &rec.ModelName, &rec.Effort, &rec.Brief,
		&rec.Status, &rec.CurrentActivity, &rec.Turn, &rec.CreatedAt, &rec.UpdatedAt,
		&rec.Result, &rec.Error, &changed, &evidence, &rec.SessionID, &rec.Provider, &rec.ModelID,
		&rec.ContextWindow, &rec.StartedAt, &rec.FinishedAt, &usage,
	)
	if err != nil {
		return rec, err
	}
	if changed != "" {
		_ = json.Unmarshal([]byte(changed), &rec.ChangedPaths)
	}
	if evidence != "" {
		_ = json.Unmarshal([]byte(evidence), &rec.TestEvidence)
	}
	if usage != "" {
		_ = json.Unmarshal([]byte(usage), &rec.UsageState)
	}
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	return rec, nil
}

var insertWorkerSQL = "INSERT INTO workers(" + workerCols + ") VALUES(" + placeholders(26) + ")"

func placeholders(n int) string {
	s := ""
	for i := 0; i < n; i++ {
		if i > 0 {
			s += ","
		}
		s += "?"
	}
	return s
}

// GetWorker fetches a worker record.
func (s *Store) GetWorker(id string) (model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getWorkerLocked(id)
}

func (s *Store) getWorkerLocked(id string) (model.WorkerRecord, error) {
	row := s.db.QueryRow("SELECT "+workerCols+" FROM workers WHERE id = ?", id)
	rec, err := scanWorker(row)
	if errors.Is(err, sql.ErrNoRows) {
		return rec, ErrNotFound
	}
	return rec, err
}

// ListWorkers returns public workers in immutable creation order
// (created_at ASC, id ASC). Status updates never reorder the list.
func (s *Store) ListWorkers() ([]model.Worker, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.listWorkersLocked()
}

func (s *Store) listWorkersLocked() ([]model.Worker, error) {
	rows, err := s.db.Query("SELECT " + workerCols + " FROM workers ORDER BY created_at ASC, id ASC")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []model.Worker{}
	for rows.Next() {
		rec, err := scanWorker(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec.Worker)
	}
	return out, rows.Err()
}

// CreateWorker inserts a worker and its created event atomically.
func (s *Store) CreateWorker(rec *model.WorkerRecord) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	changed, _ := json.Marshal(rec.ChangedPaths)
	evidence, _ := json.Marshal(rec.TestEvidence)
	usage, _ := json.Marshal(rec.UsageState)
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(insertWorkerSQL,
		rec.ID, rec.ProjectID, rec.ProfileID, rec.ProfileRevision, rec.ProfilePrompt,
		rec.Name, rec.ModelAlias, rec.ModelName, rec.Effort, rec.Brief,
		rec.Status, rec.CurrentActivity, rec.Turn, rec.CreatedAt, rec.UpdatedAt,
		rec.Result, rec.Error, string(changed), string(evidence), rec.SessionID, rec.Provider, rec.ModelID,
		rec.ContextWindow, rec.StartedAt, rec.FinishedAt, string(usage)); err != nil {
		return model.Event{}, err
	}
	ev, err := s.appendEventTx(tx, "worker.created", rec.ID, rec.Worker)
	if err != nil {
		return model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, err
	}
	s.emit(ev)
	return ev, nil
}

// CreateWorkerIdempotent inserts a Worker, its event, and the completed HTTP
// idempotency response in one SQLite transaction. A crash can therefore never
// leave a created Worker hidden behind a permanently pending requestId.
func (s *Store) CreateWorkerIdempotent(rec *model.WorkerRecord, requestID string, status int, response []byte) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec.SyncUsage()
	model.NormalizeWorker(&rec.Worker)
	changed, _ := json.Marshal(rec.ChangedPaths)
	evidence, _ := json.Marshal(rec.TestEvidence)
	usage, _ := json.Marshal(rec.UsageState)
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(insertWorkerSQL,
		rec.ID, rec.ProjectID, rec.ProfileID, rec.ProfileRevision, rec.ProfilePrompt,
		rec.Name, rec.ModelAlias, rec.ModelName, rec.Effort, rec.Brief,
		rec.Status, rec.CurrentActivity, rec.Turn, rec.CreatedAt, rec.UpdatedAt,
		rec.Result, rec.Error, string(changed), string(evidence), rec.SessionID, rec.Provider, rec.ModelID,
		rec.ContextWindow, rec.StartedAt, rec.FinishedAt, string(usage)); err != nil {
		return model.Event{}, err
	}
	ev, err := s.appendEventTx(tx, "worker.created", rec.ID, rec.Worker)
	if err != nil {
		return model.Event{}, err
	}
	if err := completeIdempotencyTx(tx, requestID, status, response); err != nil {
		return model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, err
	}
	s.emit(ev)
	return ev, nil
}
