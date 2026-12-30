package store

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"syscall"
	"time"

	qrcode "github.com/skip2/go-qrcode"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/model"
)

type pairingState struct {
	Version   int    `json:"version"`
	NodeID    string `json:"nodeId"`
	CodeHash  string `json:"codeHash"`
	ExpiresAt string `json:"expiresAt"`
	Used      bool   `json:"used"`
}

// PairingEndpoint is one reachability hint carried in the v2 pairing payload.
type PairingEndpoint struct {
	Type string `json:"type"`
	URL  string `json:"url"`
}

type qrPayload struct {
	V         int               `json:"v"`
	NodeID    string            `json:"nodeId"`
	Name      string            `json:"name"`
	Key       string            `json:"key"`
	Endpoints []PairingEndpoint `json:"endpoints"`
	Code      string            `json:"code"`
}

// PairingOutput is the fresh terminal QR data printed by `collab-node qr`.
type PairingOutput struct {
	Code      string
	ExpiresAt time.Time
	Payload   string
	QR        string
	Endpoints []PairingEndpoint
}

const pairingLockTimeout = 3 * time.Second

func pairingPath(dataDir string) string { return filepath.Join(dataDir, pairingName) }

func openPairingFile(path string, create bool) (*os.File, error) {
	flags := syscall.O_RDWR | syscall.O_CLOEXEC | syscall.O_NOFOLLOW
	if create {
		flags |= syscall.O_CREAT
	}
	fd, err := syscall.Open(path, flags, taskFileMode)
	if err != nil {
		if errors.Is(err, syscall.ENOENT) {
			return nil, ErrInvalidPairing
		}
		if errors.Is(err, syscall.ELOOP) {
			return nil, errors.New("pairing.json must not be a symlink")
		}
		return nil, fmt.Errorf("open pairing.json: %w", err)
	}
	f := os.NewFile(uintptr(fd), path)
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, err
	}
	if !info.Mode().IsRegular() {
		f.Close()
		return nil, errors.New("pairing.json must be a regular file")
	}
	if st, ok := info.Sys().(*syscall.Stat_t); !ok || int(st.Uid) != os.Geteuid() {
		f.Close()
		return nil, errors.New("pairing.json must be owned by the current user")
	}
	if info.Mode().Perm()&0o077 != 0 {
		f.Close()
		return nil, errors.New("pairing.json must not be accessible by group/other")
	}
	return f, nil
}

func lockPairingFile(f *os.File) error {
	deadline := time.Now().Add(pairingLockTimeout)
	for {
		err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB)
		if err == nil {
			return nil
		}
		if !errors.Is(err, syscall.EWOULDBLOCK) && !errors.Is(err, syscall.EAGAIN) {
			return err
		}
		if time.Now().After(deadline) {
			return errors.New("timed out waiting for pairing.json lock")
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func unlockPairingFile(f *os.File) {
	_ = syscall.Flock(int(f.Fd()), syscall.LOCK_UN)
}

func writePairingStateLocked(f *os.File, st pairingState) error {
	raw, err := json.Marshal(st)
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return err
	}
	if err := f.Truncate(0); err != nil {
		return err
	}
	if _, err := f.Write(raw); err != nil {
		return err
	}
	return f.Sync()
}

func readPairingStateLocked(f *os.File) (pairingState, error) {
	var st pairingState
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return st, ErrInvalidPairing
	}
	raw, err := io.ReadAll(io.LimitReader(f, 8<<10+1))
	if err != nil || len(raw) == 0 || len(raw) > 8<<10 {
		return st, ErrInvalidPairing
	}
	if err := strictDecode(raw, &st); err != nil {
		return st, ErrInvalidPairing
	}
	if st.Version != 1 || st.NodeID == "" || len(st.CodeHash) != 64 {
		return st, ErrInvalidPairing
	}
	if _, err := hex.DecodeString(st.CodeHash); err != nil {
		return st, ErrInvalidPairing
	}
	if _, err := time.Parse(time.RFC3339Nano, st.ExpiresAt); err != nil {
		return st, ErrInvalidPairing
	}
	return st, nil
}

// GeneratePairing creates a fresh one-time pairing code in pairing.json. It
// works whether or not Node is running and never follows paths outside the
// configured LAN origin rules. The plaintext code is never persisted.
func GeneratePairing(dataDir string) (PairingOutput, error) {
	cfg, err := config.LoadNodeConfig(dataDir)
	if err != nil {
		return PairingOutput{}, err
	}
	channelKey, err := LoadOrCreateChannelKey(dataDir)
	if err != nil {
		return PairingOutput{}, err
	}
	endpoints := make([]PairingEndpoint, 0, 2)
	lanEndpoint, lanErr := config.DeriveLANEndpoint(cfg.Listen, nil)
	if lanErr == nil {
		endpoints = append(endpoints, PairingEndpoint{Type: "lan", URL: lanEndpoint})
	} else if cfg.Relay == nil {
		return PairingOutput{}, lanErr
	}
	if cfg.Relay != nil {
		endpoints = append(endpoints, PairingEndpoint{Type: "relay", URL: cfg.Relay.URL})
	}
	if len(endpoints) == 0 {
		return PairingOutput{}, errors.New("no pairing endpoint could be derived from config.json")
	}
	path := pairingPath(dataDir)
	f, err := openPairingFile(path, true)
	if err != nil {
		return PairingOutput{}, err
	}
	defer f.Close()
	if err := f.Chmod(taskFileMode); err != nil {
		return PairingOutput{}, err
	}
	if err := lockPairingFile(f); err != nil {
		return PairingOutput{}, err
	}
	defer unlockPairingFile(f)
	now := time.Now().UTC()
	code := idgen.Token(24)
	sum := sha256.Sum256([]byte(code))
	expires := now.Add(config.PairingTTL)
	st := pairingState{
		Version: 1, NodeID: cfg.NodeID, CodeHash: hex.EncodeToString(sum[:]),
		ExpiresAt: expires.Format(time.RFC3339Nano), Used: false,
	}
	if err := writePairingStateLocked(f, st); err != nil {
		return PairingOutput{}, fmt.Errorf("write pairing.json: %w", err)
	}
	payload, err := json.Marshal(qrPayload{
		V: 2, NodeID: cfg.NodeID, Name: cfg.NodeName,
		Key: base64.StdEncoding.EncodeToString(channelKey), Endpoints: endpoints, Code: code,
	})
	if err != nil {
		return PairingOutput{}, err
	}
	q, err := qrcode.New(string(payload), qrcode.Medium)
	if err != nil {
		return PairingOutput{}, fmt.Errorf("encode pairing QR: %w", err)
	}
	return PairingOutput{Code: code, ExpiresAt: expires, Payload: string(payload), QR: q.ToSmallString(false), Endpoints: endpoints}, nil
}

// ConsumePairing validates and burns the current pairing code, then commits a
// device with a SHA-256 token hash. It holds pairing.json's flock while writing
// used=true and devices.json; a crash after consume fails closed.
func (s *Store) ConsumePairing(nodeID, code, deviceName string) (string, string, error) {
	if nodeID == "" || nodeID != s.cfg.NodeID {
		return "", "", ErrInvalidPairing
	}
	f, err := openPairingFile(pairingPath(s.dataDir), false)
	if err != nil {
		return "", "", err
	}
	defer f.Close()
	if err := lockPairingFile(f); err != nil {
		return "", "", err
	}
	defer unlockPairingFile(f)
	st, err := readPairingStateLocked(f)
	if err != nil {
		return "", "", err
	}
	if st.NodeID != nodeID || st.Used {
		return "", "", ErrInvalidPairing
	}
	exp, err := time.Parse(time.RFC3339Nano, st.ExpiresAt)
	if err != nil || !time.Now().UTC().Before(exp) {
		return "", "", ErrInvalidPairing
	}
	sum := sha256.Sum256([]byte(code))
	if subtle.ConstantTimeCompare([]byte(hex.EncodeToString(sum[:])), []byte(st.CodeHash)) != 1 {
		return "", "", ErrInvalidPairing
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed != nil {
		return "", "", s.failed
	}
	active := 0
	for _, d := range s.devices {
		if d.RevokedAt == "" {
			active++
		}
	}
	if active >= config.DefaultMaxDevices {
		return "", "", ErrLimit
	}
	token, hash := newDeviceToken()
	now := time.Now().UTC()
	dev := model.Device{ID: idgen.UUID(), Name: deviceName, TokenHash: hash, CreatedAt: now.Format(time.RFC3339Nano), LastSeenAt: now.Format(time.RFC3339Nano)}
	list := append(s.deviceListLocked(), dev)
	// Consume first: if this persists but devices commit fails, enrollment fails
	// closed and the user reruns qr.
	st.Used = true
	if err := writePairingStateLocked(f, st); err != nil {
		return "", "", fmt.Errorf("consume pairing.json: %w", err)
	}
	if err := s.hook("before_devices_write"); err != nil {
		return "", "", err
	}
	if err := s.writeDevicesListLocked(list); err != nil {
		return "", "", fmt.Errorf("commit devices.json: %w", err)
	}
	s.devices[dev.ID] = &dev
	s.deviceTokenHash[hash] = dev.ID
	return dev.ID, token, nil
}
