package store

import (
	"database/sql"
	"errors"
	"fmt"

	"collab/server/internal/config"
)

const projectCols = "id, name, root, max_workers, revision"

func scanProject(sc scanner) (config.ProjectConfig, error) {
	var p config.ProjectConfig
	err := sc.Scan(&p.ID, &p.Name, &p.Root, &p.MaxWorkers, &p.Revision)
	return p, err
}

// ListProjects returns configured projects in creation order.
func (s *Store) ListProjects() ([]config.ProjectConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query("SELECT " + projectCols + " FROM projects ORDER BY created_at ASC, id ASC")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []config.ProjectConfig{}
	for rows.Next() {
		p, err := scanProject(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// GetProject fetches one project by id.
func (s *Store) GetProject(id string) (config.ProjectConfig, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getProjectLocked(s.db, id)
}

func (s *Store) getProjectLocked(q rowQuerier, id string) (config.ProjectConfig, error) {
	p, err := scanProject(q.QueryRow("SELECT "+projectCols+" FROM projects WHERE id = ?", id))
	if errors.Is(err, sql.ErrNoRows) {
		return p, ErrNotFound
	}
	return p, err
}

// CreateProject inserts a project at revision 1.
func (s *Store) CreateProject(p *config.ProjectConfig) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var exists int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM projects WHERE id = ?`, p.ID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return ErrExists
	}
	if err := tx.QueryRow(`SELECT COUNT(*) FROM projects WHERE name = ? COLLATE NOCASE`, p.Name).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return ErrNameConflict
	}
	now := nowUTC()
	p.Revision = 1
	if _, err := tx.Exec(`INSERT INTO projects(id, name, root, max_workers, revision, created_at, updated_at) VALUES(?,?,?,?,1,?,?)`,
		p.ID, p.Name, p.Root, p.MaxWorkers, now, now); err != nil {
		if isUniqueConstraint(err, "projects.name") {
			return ErrNameConflict
		}
		if isUniqueConstraint(err, "projects.id") {
			return ErrExists
		}
		return fmt.Errorf("create project: %w", err)
	}
	return tx.Commit()
}

// UpdateProject applies an optimistic-revision update.
func (s *Store) UpdateProject(p *config.ProjectConfig) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := s.getProjectLocked(tx, p.ID)
	if err != nil {
		return err
	}
	if current.Revision != p.Revision {
		return ErrRevisionConflict
	}
	var exists int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM projects WHERE name = ? COLLATE NOCASE AND id != ?`, p.Name, p.ID).Scan(&exists); err != nil {
		return err
	}
	if exists > 0 {
		return ErrNameConflict
	}
	next := current.Revision + 1
	if _, err := tx.Exec(`UPDATE projects SET name=?, root=?, max_workers=?, revision=?, updated_at=? WHERE id=?`,
		p.Name, p.Root, p.MaxWorkers, next, nowUTC(), p.ID); err != nil {
		if isUniqueConstraint(err, "projects.name") {
			return ErrNameConflict
		}
		return fmt.Errorf("update project: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	p.Revision = next
	return nil
}

// DeleteProject removes an unreferenced project. Projects referenced by any
// Worker are rejected with ErrInUse so Worker history is never orphaned.
func (s *Store) DeleteProject(id string, revision *int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	current, err := s.getProjectLocked(tx, id)
	if err != nil {
		return err
	}
	if revision != nil && current.Revision != *revision {
		return ErrRevisionConflict
	}
	var workers int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM workers WHERE project_id = ?`, id).Scan(&workers); err != nil {
		return err
	}
	if workers > 0 {
		return ErrInUse
	}
	if _, err := tx.Exec(`DELETE FROM projects WHERE id = ?`, id); err != nil {
		return fmt.Errorf("delete project: %w", err)
	}
	return tx.Commit()
}
