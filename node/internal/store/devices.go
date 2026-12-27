package store

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"time"

	"collab/node/internal/idgen"
	"collab/node/internal/model"
)

type devicesSnapshot struct {
	Version int            `json:"version"`
	NodeID  string         `json:"nodeId"`
	Devices []model.Device `json:"devices"`
}

func (s *Store) devicesPath() string { return filepath.Join(s.dataDir, devicesName) }

func (s *Store) loadDevices(nodeID string) error {
	path := s.devicesPath()
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		s.devices = map[string]*model.Device{}
		s.deviceTokenHash = map[string]string{}
		return nil
	}
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return errors.New("devices.json must be a regular file")
	}
	if info.Mode().Perm()&0o077 != 0 {
		return errors.New("devices.json must have 0600 permissions (no group/other access)")
	}
	raw, err := readBoundedFile(path, 4<<20)
	if err != nil {
		return fmt.Errorf("read devices.json: %w", err)
	}
	var snap devicesSnapshot
	if err := strictDecode(raw, &snap); err != nil {
		return fmt.Errorf("decode devices.json: %w", err)
	}
	if snap.Version != 1 {
		return fmt.Errorf("devices.json version %d is unsupported", snap.Version)
	}
	if snap.NodeID != nodeID {
		return fmt.Errorf("devices.json nodeId %q does not match config nodeId %q; use a fresh dataDir or restore matching backup", snap.NodeID, nodeID)
	}
	s.devices = make(map[string]*model.Device, len(snap.Devices))
	s.deviceTokenHash = make(map[string]string, len(snap.Devices))
	for i := range snap.Devices {
		d := snap.Devices[i]
		if d.ID == "" || d.Name == "" || d.TokenHash == "" {
			return errors.New("devices.json contains an invalid device entry")
		}
		if _, dup := s.devices[d.ID]; dup {
			return fmt.Errorf("devices.json contains duplicate device id %q", d.ID)
		}
		if _, dup := s.deviceTokenHash[d.TokenHash]; dup {
			return fmt.Errorf("devices.json contains duplicate token hash for device %q", d.ID)
		}
		dc := d
		s.devices[d.ID] = &dc
		s.deviceTokenHash[d.TokenHash] = d.ID
	}
	return nil
}

func (s *Store) deviceListLocked() []model.Device {
	list := make([]model.Device, 0, len(s.devices))
	for _, d := range s.devices {
		list = append(list, *d)
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].CreatedAt != list[j].CreatedAt {
			return list[i].CreatedAt < list[j].CreatedAt
		}
		return list[i].ID < list[j].ID
	})
	return list
}

func (s *Store) writeDevicesListLocked(list []model.Device) error {
	raw, err := json.MarshalIndent(devicesSnapshot{Version: 1, NodeID: s.cfg.NodeID, Devices: list}, "", "  ")
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	return atomicWriteFile(s.devicesPath(), raw, taskFileMode)
}

func (s *Store) persistDevicesLocked() error {
	return s.writeDevicesListLocked(s.deviceListLocked())
}

// FindActiveDeviceByTokenHash authenticates a device from its SHA-256 token
// hash. Revoked or unknown devices are rejected.
func (s *Store) FindActiveDeviceByTokenHash(hash string) (model.Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	id, ok := s.deviceTokenHash[hash]
	if !ok {
		return model.Device{}, ErrNotFound
	}
	d := s.devices[id]
	if d == nil || d.RevokedAt != "" {
		return model.Device{}, ErrNotFound
	}
	return *d, nil
}

// TouchDevice updates lastSeenAt at most once per 15 seconds and persists the
// small devices snapshot atomically. Failure never blocks requests.
func (s *Store) TouchDevice(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	d := s.devices[id]
	if d == nil || d.RevokedAt != "" {
		return
	}
	now := time.Now().UTC()
	if t, err := time.Parse(time.RFC3339Nano, d.LastSeenAt); err == nil && now.Sub(t) < 15*time.Second {
		return
	}
	d.LastSeenAt = now.Format(time.RFC3339Nano)
	_ = s.persistDevicesLocked()
}

func newDeviceToken() (token, hash string) {
	token = idgen.Token(32)
	sum := sha256.Sum256([]byte(token))
	return token, hex.EncodeToString(sum[:])
}
