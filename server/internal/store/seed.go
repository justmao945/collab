package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"

	"collab/server/internal/config"
)

// SeedBuiltinDefaults performs one-time initialization of the built-in model
// catalog and Profile templates. It never overwrites existing rows, preserves
// later user edits/archives, and records a meta marker so deleted/archived
// built-ins are not recreated on subsequent starts.
func (s *Store) SeedBuiltinDefaults() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var marker string
	err = tx.QueryRow(`SELECT value FROM meta WHERE key = ?`, config.BuiltinSeedVersion).Scan(&marker)
	if err == nil && marker == "1" {
		return nil
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	now := nowUTC()
	for _, m := range config.BuiltinModels() {
		var exists int
		if err := tx.QueryRow(`SELECT COUNT(*) FROM models WHERE alias = ?`, m.Alias).Scan(&exists); err != nil {
			return err
		}
		if exists > 0 {
			continue
		}
		efforts, err := json.Marshal(m.Efforts)
		if err != nil {
			return fmt.Errorf("encode builtin model efforts: %w", err)
		}
		if _, err := tx.Exec(`INSERT INTO models(alias, name, provider, model_id, efforts, default_effort, revision, created_at, updated_at) VALUES(?,?,?,?,?,?,1,?,?)`,
			m.Alias, m.Name, m.Provider, m.ModelID, string(efforts), m.DefaultEffort, now, now); err != nil {
			return fmt.Errorf("seed model %s: %w", m.Alias, err)
		}
	}
	for _, p := range config.BuiltinProfiles() {
		var exists int
		if err := tx.QueryRow(`SELECT COUNT(*) FROM profiles WHERE id = ? OR slug = ?`, p.ID, p.Slug).Scan(&exists); err != nil {
			return err
		}
		if exists > 0 {
			continue
		}
		if _, err := tx.Exec(`INSERT INTO profiles(id, slug, name, intended_use, prompt, model_alias, effort, revision, archived, created_at, updated_at) VALUES(?,?,?,?,?,?,?,1,0,?,?)`,
			p.ID, p.Slug, p.Name, p.IntendedUse, p.Prompt, p.ModelAlias, p.Effort, now, now); err != nil {
			if isUniqueConstraint(err, "profiles.slug") || isUniqueConstraint(err, "profiles.id") {
				continue
			}
			return fmt.Errorf("seed profile %s: %w", p.ID, err)
		}
	}
	if _, err := tx.Exec(`INSERT INTO meta(key, value) VALUES(?, '1') ON CONFLICT(key) DO UPDATE SET value = excluded.value`, config.BuiltinSeedVersion); err != nil {
		return err
	}
	return tx.Commit()
}
