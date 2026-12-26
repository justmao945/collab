package api

import (
	"encoding/base64"
	"encoding/json"
	"sort"
	"sync"
	"time"

	qrcode "github.com/skip2/go-qrcode"

	"collab/server/internal/idgen"
)

const maxActivePairingCodes = 16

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

func (p *pairingManager) purgeLocked() {
	now := p.now()
	for code, c := range p.codes {
		if !c.ExpiresAt.After(now) {
			delete(p.codes, code)
		}
	}
}

func (p *pairingManager) Create() (pairingCode, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.purgeLocked()
	if len(p.codes) >= maxActivePairingCodes {
		return pairingCode{}, false
	}
	c := pairingCode{Code: idgen.Token(16), ExpiresAt: p.now().Add(p.ttl)}
	p.codes[c.Code] = c
	return c, true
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

func (p *pairingManager) List() []pairingCode {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.purgeLocked()
	out := make([]pairingCode, 0, len(p.codes))
	for _, c := range p.codes {
		out = append(out, c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].ExpiresAt.Before(out[j].ExpiresAt) })
	return out
}

func (p *pairingManager) Revoke(code string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if _, ok := p.codes[code]; !ok {
		return false
	}
	delete(p.codes, code)
	return true
}

// qrPayload is the exact JSON scanned by the Android app. Field order is
// intentionally v, origin, code, spki, name.
type qrPayload struct {
	V      int    `json:"v"`
	Origin string `json:"origin"`
	Code   string `json:"code"`
	SPKI   string `json:"spki"`
	Name   string `json:"name"`
}

type pairingView struct {
	Code         string    `json:"code"`
	ExpiresAt    string    `json:"expiresAt"`
	Payload      qrPayload `json:"payload"`
	QRPayload    string    `json:"qrPayload"`
	QRPNGDataURL string    `json:"qrPngDataUrl"`
}

func buildPairingView(code string, expiresAt time.Time, origin, spki, name string) (pairingView, error) {
	payload := qrPayload{V: 1, Origin: origin, Code: code, SPKI: spki, Name: name}
	raw, err := json.Marshal(payload)
	if err != nil {
		return pairingView{}, err
	}
	png, err := qrcode.Encode(string(raw), qrcode.Medium, 512)
	if err != nil {
		return pairingView{}, err
	}
	return pairingView{
		Code:         code,
		ExpiresAt:    expiresAt.UTC().Format(time.RFC3339),
		Payload:      payload,
		QRPayload:    string(raw),
		QRPNGDataURL: "data:image/png;base64," + base64.StdEncoding.EncodeToString(png),
	}, nil
}
