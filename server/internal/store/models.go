package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"collab/server/internal/config"
)

const modelCols = "alias, name, provider, model_id, efforts, default_effort, revision"

func scanModel(sc scanner) (config.ModelConfig, error) {
	var m config.ModelConfig
	var effortsJSON string
	err := sc.Scan(&m.Alias, &m.Name, &m.Provider, &m.ModelID, &effortsJSON, &m.DefaultEffort, &m.Revision)
	if err != nil {
		return m, err
	}
	if effortsJSON != "" {
		if err := json.Unmarshal([]byte(effortsJSON), &m.Efforts); err != nil {
			return m, fmt.Errorf("decode model efforts: %w", err)
		}
	}
	if m.Efforts == nil {
		m.Efforts = []string{}
	}
	return m, nil
}

// ListModels returns the non-secret model catalog in creation order.
func (s *Store) ListModels() ([]config.ModelConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT " + modelCols + " FROM models ORDER BY created_at ASC, alias ASC")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []config.ModelConfig{}
	for rows.Next() {
		m, err := scanModel(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

// GetModel fetches one catalog model by alias.
func (s *Store) GetModel(alias string) (config.ModelConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := scanModel(s.db.QueryRow("SELECT "+modelCols+" FROM models WHERE alias = ?", alias))
	if errors.Is(err, sql.ErrNoRows) {
		return m, ErrNotFound
	}
	return m, err
}

func (s *Store) getModelLocked(q rowQuerier, alias string) (config.ModelConfig, error) {
	m, err := scanModel(q.QueryRow("SELECT "+modelCols+" FROM models WHERE alias = ?", alias))
	if errors.Is(err, sql.ErrNoRows) {
		return m, ErrNotFound
	}
	return m, err
}

// CreateModel inserts a catalog model at revision 1.
func (s *Store) CreateModel(m *config.ModelConfig) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var exists int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM models WHERE alias = ?`, m.Alias).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return ErrExists
	}
	efforts, err := json.Marshal(m.Efforts)
	if err != nil {
		return fmt.Errorf("encode model efforts: %w", err)
	}
	now := nowUTC()
	m.Revision = 1
	if _, err := tx.Exec(`INSERT INTO models(alias, name, provider, model_id, efforts, default_effort, revision, created_at, updated_at) VALUES(?,?,?,?,?,?,1,?,?)`,
		m.Alias, m.Name, m.Provider, m.ModelID, string(efforts), m.DefaultEffort, now, now); err != nil {
		if isUniqueConstraint(err, "models.alias") {
			return ErrExists
		}
		return fmt.Errorf("create model: %w", err)
	}
	return tx.Commit()
}

// UpdateModel applies an optimistic-revision update. Alias is immutable.
func (s *Store) UpdateModel(m *config.ModelConfig) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := s.getModelLocked(tx, m.Alias)
	if err != nil {
		return err
	}
	if current.Revision != m.Revision {
		return ErrRevisionConflict
	}
	efforts, err := json.Marshal(m.Efforts)
	if err != nil {
		return fmt.Errorf("encode model efforts: %w", err)
	}
	next := current.Revision + 1
	if _, err := tx.Exec(`UPDATE models SET name=?, provider=?, model_id=?, efforts=?, default_effort=?, revision=?, updated_at=? WHERE alias=?`,
		m.Name, m.Provider, m.ModelID, string(efforts), m.DefaultEffort, next, nowUTC(), m.Alias); err != nil {
		return fmt.Errorf("update model: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	m.Revision = next
	return nil
}

// DeleteModel removes a catalog entry only when no Profile or Worker refers to
// it; otherwise ErrInUse is returned.
func (s *Store) DeleteModel(alias string, revision *int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := s.getModelLocked(tx, alias)
	if err != nil {
		return err
	}
	if revision != nil && current.Revision != *revision {
		return ErrRevisionConflict
	}
	var refs int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM profiles WHERE model_alias = ?`, alias).Scan(&refs); err != nil {
		return err
	}
	if refs == 0 {
		if err := tx.QueryRow(`SELECT COUNT(*) FROM workers WHERE model_alias = ?`, alias).Scan(&refs); err != nil {
			return err
		}
	}
	if refs > 0 {
		return ErrInUse
	}
	if _, err := tx.Exec(`DELETE FROM models WHERE alias = ?`, alias); err != nil {
		return fmt.Errorf("delete model: %w", err)
	}
	return tx.Commit()
}
