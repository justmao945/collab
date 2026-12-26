package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"collab/server/internal/config"
)

// GetSettings returns the single persisted settings row. found is false on a
// fresh database that has not been bootstrapped yet.
func (s *Store) GetSettings() (config.Settings, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getSettingsLocked()
}

func (s *Store) getSettingsLocked() (config.Settings, bool, error) {
	var st config.Settings
	var limitsJSON string
	err := s.db.QueryRow(`SELECT name, public_origin, limits, revision FROM settings WHERE id = 1`).
		Scan(&st.Name, &st.PublicOrigin, &limitsJSON, &st.Revision)
	if errors.Is(err, sql.ErrNoRows) {
		return st, false, nil
	}
	if err != nil {
		return st, false, err
	}
	if err := json.Unmarshal([]byte(limitsJSON), &st.Limits); err != nil {
		return st, false, fmt.Errorf("decode settings limits: %w", err)
	}
	st.Limits = config.NormalizeStoredLimits(st.Limits)
	return st, true, nil
}

// CreateSettings inserts the initial settings row at revision 1.
func (s *Store) CreateSettings(st *config.Settings) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	limitsJSON, err := json.Marshal(st.Limits)
	if err != nil {
		return fmt.Errorf("encode settings limits: %w", err)
	}
	_, err = s.db.Exec(`INSERT INTO settings(id, name, public_origin, limits, revision, updated_at) VALUES(1,?,?,?,1,?)`,
		st.Name, st.PublicOrigin, string(limitsJSON), nowUTC())
	if err != nil {
		if isUniqueConstraint(err, "settings.id") || isUniqueConstraint(err, "PRIMARY KEY") {
			return ErrExists
		}
		return fmt.Errorf("create settings: %w", err)
	}
	st.Revision = 1
	return nil
}

// UpdateSettings replaces mutable settings fields using optimistic revision
// checking. Revision increments on success.
func (s *Store) UpdateSettings(st *config.Settings) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, found, err := getSettingsTx(tx)
	if err != nil {
		return err
	}
	if !found {
		return ErrNotFound
	}
	if current.Revision != st.Revision {
		return ErrRevisionConflict
	}
	limitsJSON, err := json.Marshal(st.Limits)
	if err != nil {
		return fmt.Errorf("encode settings limits: %w", err)
	}
	next := current.Revision + 1
	if _, err := tx.Exec(`UPDATE settings SET name = ?, public_origin = ?, limits = ?, revision = ?, updated_at = ? WHERE id = 1`,
		st.Name, st.PublicOrigin, string(limitsJSON), next, nowUTC()); err != nil {
		return fmt.Errorf("update settings: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	st.Revision = next
	return nil
}

func getSettingsTx(tx *sql.Tx) (config.Settings, bool, error) {
	var st config.Settings
	var limitsJSON string
	err := tx.QueryRow(`SELECT name, public_origin, limits, revision FROM settings WHERE id = 1`).
		Scan(&st.Name, &st.PublicOrigin, &limitsJSON, &st.Revision)
	if errors.Is(err, sql.ErrNoRows) {
		return st, false, nil
	}
	if err != nil {
		return st, false, err
	}
	if err := json.Unmarshal([]byte(limitsJSON), &st.Limits); err != nil {
		return st, false, fmt.Errorf("decode settings limits: %w", err)
	}
	st.Limits = config.NormalizeStoredLimits(st.Limits)
	return st, true, nil
}

// ApplyLimits updates the retention and count caps used by subsequent store
// operations.
func (s *Store) ApplyLimits(l config.LimitsConfig) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if l.EventRetention > 0 {
		s.eventRetention = l.EventRetention
	}
	if l.LogRetention > 0 {
		s.logRetention = l.LogRetention
	}
	if l.MaxProfiles > 0 {
		s.maxProfiles = l.MaxProfiles
	}
	if l.MaxDevices > 0 {
		s.maxDevices = l.MaxDevices
	}
}
