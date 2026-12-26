package api

import (
	"encoding/json"
	"fmt"
	"sync"
	"time"

	qrcode "github.com/skip2/go-qrcode"

	"collab/node/internal/idgen"
)

type pairingCode struct {
	Code      string
	ExpiresAt time.Time
}

type pairingManager struct {
	mu    sync.Mutex
	ttl   time.Duration
	codes map[string]pairingCode
	now   func() time.Time
}

func newPairingManager(ttl time.Duration) *pairingManager {
	return &pairingManager{ttl: ttl, codes: map[string]pairingCode{}, now: time.Now}
}

// SetTTL updates the lifetime applied to newly created pairing codes.
func (p *pairingManager) SetTTL(ttl time.Duration) {
	if ttl <= 0 {
		return
	}
	p.mu.Lock()
	p.ttl = ttl
	p.mu.Unlock()
}

func (p *pairingManager) purgeLocked() {
	now := p.now()
	for code, c := range p.codes {
		if !c.ExpiresAt.After(now) {
			delete(p.codes, code)
		}
	}
}

// CreateFresh replaces any active pairing code with a new one-time code.
func (p *pairingManager) CreateFresh() pairingCode {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.purgeLocked()
	c := pairingCode{Code: idgen.Token(16), ExpiresAt: p.now().Add(p.ttl)}
	p.codes = map[string]pairingCode{c.Code: c}
	return c
}

// Consume validates and burns a one-time pairing code.
func (p *pairingManager) Consume(code string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.purgeLocked()
	c, ok := p.codes[code]
	if !ok {
		return false
	}
	delete(p.codes, code)
	return c.ExpiresAt.After(p.now())
}

// qrPayload is the exact JSON scanned by the Android app. Field order is
// intentionally v, origin, code, name. The LAN origin is plaintext HTTP on the
// trusted LAN; the QR carries only that origin, a one-time code, and the node
// name — never device credentials.
type qrPayload struct {
	V      int    `json:"v"`
	Origin string `json:"origin"`
	Code   string `json:"code"`
	Name   string `json:"name"`
}

// TerminalPairing is a fresh terminal/QR pairing code for pairing a device.
type TerminalPairing struct {
	Code      string
	ExpiresAt time.Time
	Payload   string
	QR        string
}

func buildQRPayload(origin, name, code string) (string, error) {
	payload := qrPayload{V: 1, Origin: origin, Code: code, Name: name}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

// CreatePairingCode replaces any prior pairing code with a fresh one-time code
// and renders the exact QR payload as a compact terminal QR code.
func (s *Node) CreatePairingCode() (TerminalPairing, error) {
	code := s.pairing.CreateFresh()
	settings := s.currentSettings()
	payload, err := buildQRPayload(settings.PublicOrigin, settings.Name, code.Code)
	if err != nil {
		return TerminalPairing{}, fmt.Errorf("encode pairing payload: %w", err)
	}
	qr, err := qrcode.New(payload, qrcode.Medium)
	if err != nil {
		return TerminalPairing{}, fmt.Errorf("encode pairing QR: %w", err)
	}
	return TerminalPairing{
		Code:      code.Code,
		ExpiresAt: code.ExpiresAt,
		Payload:   payload,
		QR:        qr.ToSmallString(false),
	}, nil
}
