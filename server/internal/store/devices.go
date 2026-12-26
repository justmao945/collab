package store

import (
	"database/sql"
	"errors"
	"time"

	"collab/server/internal/idgen"
	"collab/server/internal/model"
)

// CreateDevice stores a new paired device with only the token hash.
func (s *Store) CreateDevice(name, tokenHash string) (model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Device{}, err
	}
	defer tx.Rollback()
	var count int
	if err := tx.QueryRow(`SELECT COUNT(*) FROM devices WHERE revoked_at = ''`).Scan(&count); err != nil {
		return model.Device{}, err
	}
	if count >= s.maxDevices {
		return model.Device{}, ErrLimit
	}
	now := nowUTC()
	d := model.Device{
		ID:         idgen.UUID(),
		Name:       name,
		CreatedAt:  now,
		LastSeenAt: now,
	}
	if _, err := tx.Exec(`INSERT INTO devices(id, name, token_hash, created_at, last_seen_at, revoked_at) VALUES(?,?,?,?,?,'')`,
		d.ID, d.Name, tokenHash, d.CreatedAt, d.LastSeenAt); err != nil {
		return model.Device{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Device{}, err
	}
	return d, nil
}

// FindActiveDeviceByTokenHash returns a non-revoked device for an auth token hash.
func (s *Store) FindActiveDeviceByTokenHash(hash string) (model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var d model.Device
	err := s.db.QueryRow(`SELECT id, name, created_at, last_seen_at, revoked_at FROM devices WHERE token_hash = ? AND revoked_at = ''`, hash).
		Scan(&d.ID, &d.Name, &d.CreatedAt, &d.LastSeenAt, &d.RevokedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return d, ErrNotFound
	}
	return d, err
}

// GetDevice fetches a device even if revoked.
func (s *Store) GetDevice(id string) (model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getDeviceLocked(id)
}

func (s *Store) getDeviceLocked(id string) (model.Device, error) {
	var d model.Device
	err := s.db.QueryRow(`SELECT id, name, created_at, last_seen_at, revoked_at FROM devices WHERE id = ?`, id).
		Scan(&d.ID, &d.Name, &d.CreatedAt, &d.LastSeenAt, &d.RevokedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return d, ErrNotFound
	}
	return d, err
}

// ListDevices returns all devices (including revoked) newest first.
func (s *Store) ListDevices() ([]model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`SELECT id, name, created_at, last_seen_at, revoked_at FROM devices ORDER BY created_at DESC, rowid DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []model.Device{}
	for rows.Next() {
		var d model.Device
		if err := rows.Scan(&d.ID, &d.Name, &d.CreatedAt, &d.LastSeenAt, &d.RevokedAt); err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

// RevokeDevice marks a device revoked and returns it.
func (s *Store) RevokeDevice(id string) (model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Device{}, err
	}
	defer tx.Rollback()
	var d model.Device
	err = tx.QueryRow(`SELECT id, name, created_at, last_seen_at, revoked_at FROM devices WHERE id = ?`, id).
		Scan(&d.ID, &d.Name, &d.CreatedAt, &d.LastSeenAt, &d.RevokedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return d, ErrNotFound
	}
	if err != nil {
		return d, err
	}
	if d.RevokedAt == "" {
		d.RevokedAt = nowUTC()
		if _, err := tx.Exec(`UPDATE devices SET revoked_at = ? WHERE id = ?`, d.RevokedAt, id); err != nil {
			return model.Device{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return model.Device{}, err
	}
	return d, nil
}

// TouchDevice updates last_seen_at if older than 15 seconds.
func (s *Store) TouchDevice(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var last string
	if err := s.db.QueryRow(`SELECT last_seen_at FROM devices WHERE id = ?`, id).Scan(&last); err != nil {
		return
	}
	if t, err := time.Parse(time.RFC3339Nano, last); err == nil && time.Since(t) < 15*time.Second {
		return
	}
	_, _ = s.db.Exec(`UPDATE devices SET last_seen_at = ? WHERE id = ?`, nowUTC(), id)
}
