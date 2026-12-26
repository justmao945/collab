package store

import (
	"database/sql"
	"errors"
	"fmt"

	"collab/server/internal/model"
)

// ListProfiles returns all profiles including archived ones, oldest first.
func (s *Store) ListProfiles() ([]model.Profile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.listProfilesLocked()
}

func (s *Store) listProfilesLocked() ([]model.Profile, error) {
	rows, err := s.db.Query(`SELECT id, slug, name, intended_use, prompt, model_alias, effort, tool_policy, default_project_id, revision, archived FROM profiles ORDER BY created_at ASC, rowid ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []model.Profile{}
	for rows.Next() {
		var p model.Profile
		var archived int
		if err := rows.Scan(&p.ID, &p.Slug, &p.Name, &p.IntendedUse, &p.Prompt, &p.ModelAlias, &p.Effort, &p.ToolPolicy, &p.DefaultProjectID, &p.Revision, &archived); err != nil {
			return nil, err
		}
		p.Archived = archived != 0
		out = append(out, p)
	}
	return out, rows.Err()
}

// GetProfile fetches one profile.
func (s *Store) GetProfile(id string) (model.Profile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getProfileLocked(s.db, id)
}

type rowQuerier interface {
	QueryRow(query string, args ...any) *sql.Row
}

func (s *Store) getProfileLocked(q rowQuerier, id string) (model.Profile, error) {
	var p model.Profile
	var archived int
	err := q.QueryRow(`SELECT id, slug, name, intended_use, prompt, model_alias, effort, tool_policy, default_project_id, revision, archived FROM profiles WHERE id = ?`, id).
		Scan(&p.ID, &p.Slug, &p.Name, &p.IntendedUse, &p.Prompt, &p.ModelAlias, &p.Effort, &p.ToolPolicy, &p.DefaultProjectID, &p.Revision, &archived)
	if errors.Is(err, sql.ErrNoRows) {
		return p, ErrNotFound
	}
	if err != nil {
		return p, err
	}
	p.Archived = archived != 0
	return p, nil
}

// CreateProfile inserts a profile with revision 1.
func (s *Store) CreateProfile(p *model.Profile) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var count int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM profiles`).Scan(&count); err != nil {
		return err
	}
	if count >= s.maxProfiles {
		return ErrLimit
	}
	now := nowUTC()
	p.Revision = 1
	p.Archived = false
	if _, err := tx.Exec(`INSERT INTO profiles(id, slug, name, intended_use, prompt, model_alias, effort, tool_policy, default_project_id, revision, archived, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,1,0,?,?)`,
		p.ID, p.Slug, p.Name, p.IntendedUse, p.Prompt, p.ModelAlias, p.Effort, p.ToolPolicy, p.DefaultProjectID, now, now); err != nil {
		if isUniqueConstraint(err, "profiles.slug") {
			return ErrSlugConflict
		}
		return fmt.Errorf("create profile: %w", err)
	}
	return tx.Commit()
}

// UpdateProfile applies an optimistic-revision update; edits never mutate
// existing worker snapshots.
func (s *Store) UpdateProfile(p *model.Profile) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := s.getProfileLocked(tx, p.ID)
	if err != nil {
		return err
	}
	if current.Archived {
		return ErrArchived
	}
	if current.Revision != p.Revision {
		return ErrRevisionConflict
	}
	now := nowUTC()
	nextRevision := current.Revision + 1
	if _, err := tx.Exec(`UPDATE profiles SET slug=?, name=?, intended_use=?, prompt=?, model_alias=?, effort=?, tool_policy=?, default_project_id=?, revision=?, updated_at=? WHERE id=?`,
		p.Slug, p.Name, p.IntendedUse, p.Prompt, p.ModelAlias, p.Effort, p.ToolPolicy, p.DefaultProjectID, nextRevision, now, p.ID); err != nil {
		if isUniqueConstraint(err, "profiles.slug") {
			return ErrSlugConflict
		}
		return fmt.Errorf("update profile: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	p.Revision = nextRevision
	p.Archived = false
	return nil
}

// ArchiveProfile archives a profile. If revision is non-nil it must match the
// current revision (optimistic concurrency).
func (s *Store) ArchiveProfile(id string, revision *int) (model.Profile, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Profile{}, err
	}
	defer tx.Rollback()
	current, err := s.getProfileLocked(tx, id)
	if err != nil {
		return model.Profile{}, err
	}
	if revision != nil && current.Revision != *revision {
		return model.Profile{}, ErrRevisionConflict
	}
	if current.Archived {
		return current, nil
	}
	now := nowUTC()
	next := current.Revision + 1
	if _, err := tx.Exec(`UPDATE profiles SET archived=1, revision=?, updated_at=? WHERE id=?`, next, now, id); err != nil {
		return model.Profile{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Profile{}, err
	}
	current.Archived = true
	current.Revision = next
	return current, nil
}
