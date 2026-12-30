package store

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

const (
	channelName   = "channel.json"
	channelMode   = 0o600
	maxChannelLen = 4096
)

type channelState struct {
	Version int    `json:"version"`
	Key     string `json:"key"`
}

// ChannelKey loads the Node channel key from channel.json, creating it
// atomically when missing. A missing channel.json with existing devices.json
// or task JSONL fails closed so a lost key cannot silently orphan pairing.
func (s *Store) ChannelKey() ([]byte, error) {
	return LoadOrCreateChannelKey(s.dataDir)
}

// LoadOrCreateChannelKey strictly loads <dataDir>/channel.json or creates it
// with a fresh 32-byte key when the dataDir has no authoritative pairing state.
func LoadOrCreateChannelKey(dataDir string) ([]byte, error) {
	path := filepath.Join(dataDir, channelName)
	key, err := loadChannelKey(path)
	if err == nil {
		return key, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	if pairingStatePresent(dataDir) {
		return nil, errors.New("channel.json is missing but devices.json or tasks exist; delete devices.json and tasks/*.jsonl to re-pair with a new channel key")
	}
	rawKey, err := randomChannelKey()
	if err != nil {
		return nil, err
	}
	state := channelState{Version: 1, Key: base64.StdEncoding.EncodeToString(rawKey)}
	raw, err := json.Marshal(state)
	if err != nil {
		return nil, err
	}
	raw = append(raw, '\n')
	if err := createChannelFile(dataDir, path, raw); err != nil {
		if errors.Is(err, os.ErrExist) {
			// Another process (serve vs qr) created it first; load that key.
			return loadChannelKey(path)
		}
		return nil, err
	}
	return rawKey, nil
}

func randomChannelKey() ([]byte, error) {
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		return nil, fmt.Errorf("channel key: %w", err)
	}
	return b[:], nil
}

func pairingStatePresent(dataDir string) bool {
	if info, err := os.Lstat(filepath.Join(dataDir, devicesName)); err == nil && info.Mode().IsRegular() {
		return true
	}
	entries, err := os.ReadDir(filepath.Join(dataDir, tasksDirName))
	if err != nil {
		return false
	}
	for _, e := range entries {
		if !e.IsDir() && strings.HasSuffix(e.Name(), ".jsonl") {
			return true
		}
	}
	return false
}

func loadChannelKey(path string) ([]byte, error) {
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, errors.New("channel.json must be a regular file, not a symlink")
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || int(st.Uid) != os.Geteuid() {
		return nil, errors.New("channel.json must be owned by the current user")
	}
	if info.Mode().Perm() != channelMode {
		return nil, errors.New("channel.json must have 0600 permissions")
	}
	if info.Size() <= 0 || info.Size() > maxChannelLen {
		return nil, errors.New("channel.json has invalid size")
	}
	raw, err := readBoundedFile(path, maxChannelLen)
	if err != nil {
		return nil, fmt.Errorf("read channel.json: %w", err)
	}
	var state channelState
	if err := strictDecode(raw, &state); err != nil {
		return nil, fmt.Errorf("decode channel.json: %w", err)
	}
	if state.Version != 1 {
		return nil, fmt.Errorf("channel.json version %d is unsupported", state.Version)
	}
	if strings.ContainsAny(state.Key, " \t\r\n") {
		return nil, errors.New("channel.json key must be canonical standard base64")
	}
	key, err := base64.StdEncoding.Strict().DecodeString(state.Key)
	if err != nil || len(key) != 32 || base64.StdEncoding.EncodeToString(key) != state.Key {
		return nil, errors.New("channel.json key must encode exactly 32 bytes")
	}
	return key, nil
}

// createChannelFile atomically creates path via temp+fsync+link+dir fsync.
// Link refuses to replace an existing file so concurrent creators converge on
// one persisted key.
func createChannelFile(dir, path string, data []byte) error {
	tmp, err := tempPath(dir, channelName)
	if err != nil {
		return err
	}
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmp)
		}
	}()
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, channelMode)
	if err != nil {
		return err
	}
	if err := f.Chmod(channelMode); err != nil {
		f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Link(tmp, path); err != nil {
		return err
	}
	if err := os.Remove(tmp); err != nil {
		return err
	}
	cleanup = false
	return syncDir(dir)
}
