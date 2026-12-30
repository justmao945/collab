package channel

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"
	"unicode/utf8"
)

// MessageType matches the two WebSocket data frame kinds used by the channel.
type MessageType int

const (
	MessageText MessageType = iota + 1
	MessageBinary
)

const (
	MaxTextControlBytes   = 64 << 10
	MaxBinaryPayloadBytes = (8 << 20) + 64

	RelayFrameMagic byte = 0xC1
	RelayKindText   byte = 0x01
	RelayKindBinary byte = 0x02
)

var nodeIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`)

// ValidNodeID reports whether id is safe for URL paths and control framing.
func ValidNodeID(id string) bool { return nodeIDPattern.MatchString(id) }

// DecodeB64 decodes standard padded base64 strictly (canonical encoding, no
// whitespace).
func DecodeB64(s string) ([]byte, error) {
	if strings.ContainsAny(s, " \t\r\n") {
		return nil, fmt.Errorf("%w: base64 contains whitespace", ErrBadFrame)
	}
	b, err := base64.StdEncoding.Strict().DecodeString(s)
	if err != nil || base64.StdEncoding.EncodeToString(b) != s {
		return nil, fmt.Errorf("%w: invalid base64", ErrBadFrame)
	}
	return b, nil
}

// EncodeB64 encodes bytes with standard padded base64.
func EncodeB64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

func decodeStrictJSON(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return fmt.Errorf("%w: %v", ErrBadFrame, err)
	}
	var extra any
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		return fmt.Errorf("%w: trailing JSON data", ErrBadFrame)
	}
	return nil
}

// ControlType returns the "type" field of a JSON text control frame.
func ControlType(raw []byte) (string, error) {
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(raw, &obj); err != nil || obj == nil {
		return "", fmt.Errorf("%w: control frame is not a JSON object", ErrBadFrame)
	}
	typeRaw, ok := obj["type"]
	if !ok {
		return "", fmt.Errorf("%w: control frame missing type", ErrBadFrame)
	}
	var typ string
	if err := json.Unmarshal(typeRaw, &typ); err != nil || typ == "" {
		return "", fmt.Errorf("%w: control frame has invalid type", ErrBadFrame)
	}
	return typ, nil
}

// Challenge is the server's handshake challenge.
type Challenge struct {
	Type  string `json:"type"`
	V     int    `json:"v"`
	Nonce string `json:"nonce"`
}

// Hello is the App's handshake response.
type Hello struct {
	Type        string `json:"type"`
	V           int    `json:"v"`
	NodeID      string `json:"nodeId"`
	ClientNonce string `json:"clientNonce"`
	SaltA       string `json:"saltA"`
	MAC         string `json:"mac"`
}

// Welcome is the server's handshake completion.
type Welcome struct {
	Type     string `json:"type"`
	V        int    `json:"v"`
	SaltN    string `json:"saltN"`
	NodeName string `json:"nodeName"`
	Version  string `json:"version"`
}

// NewChallenge creates a fresh challenge with a 16-byte nonce.
func NewChallenge() (Challenge, []byte, error) {
	nonce, err := RandomBytes(ChallengeNonceSize)
	if err != nil {
		return Challenge{}, nil, err
	}
	return Challenge{Type: "challenge", V: 1, Nonce: EncodeB64(nonce)}, nonce, nil
}

// MarshalChallenge encodes c as a TEXT frame payload.
func MarshalChallenge(c Challenge) ([]byte, error) { return json.Marshal(c) }

// ParseChallenge validates a challenge frame and returns its nonce bytes.
func ParseChallenge(raw []byte) (Challenge, []byte, error) {
	var c Challenge
	if err := decodeStrictJSON(raw, &c); err != nil {
		return c, nil, err
	}
	if c.Type != "challenge" || c.V != 1 {
		return c, nil, fmt.Errorf("%w: bad challenge header", ErrBadFrame)
	}
	nonce, err := DecodeB64(c.Nonce)
	if err != nil || len(nonce) != ChallengeNonceSize {
		return c, nil, fmt.Errorf("%w: challenge nonce must be 16 bytes", ErrBadFrame)
	}
	return c, nonce, nil
}

// MarshalHello encodes h as a TEXT frame payload.
func MarshalHello(h Hello) ([]byte, error) { return json.Marshal(h) }

// ParseHello strictly validates a hello control object and its field sizes.
func ParseHello(raw []byte) (Hello, error) {
	var h Hello
	if err := decodeStrictJSON(raw, &h); err != nil {
		return h, err
	}
	if h.Type != "hello" || h.V != 1 {
		return h, fmt.Errorf("%w: bad hello header", ErrBadFrame)
	}
	if !ValidNodeID(h.NodeID) {
		return h, fmt.Errorf("%w: invalid nodeId", ErrBadFrame)
	}
	cn, err := DecodeB64(h.ClientNonce)
	if err != nil || len(cn) != ClientNonceSize {
		return h, fmt.Errorf("%w: clientNonce must be 16 bytes", ErrBadFrame)
	}
	sa, err := DecodeB64(h.SaltA)
	if err != nil || len(sa) != SaltSize {
		return h, fmt.Errorf("%w: saltA must be 32 bytes", ErrBadFrame)
	}
	mac, err := DecodeB64(h.MAC)
	if err != nil || len(mac) != MACSize {
		return h, fmt.Errorf("%w: mac must be 32 bytes", ErrBadFrame)
	}
	return h, nil
}

// HelloFields decodes the validated binary fields of h.
func HelloFields(h Hello) (clientNonce, saltA, mac []byte, err error) {
	if clientNonce, err = DecodeB64(h.ClientNonce); err != nil || len(clientNonce) != ClientNonceSize {
		return nil, nil, nil, fmt.Errorf("%w: clientNonce must be 16 bytes", ErrBadFrame)
	}
	if saltA, err = DecodeB64(h.SaltA); err != nil || len(saltA) != SaltSize {
		return nil, nil, nil, fmt.Errorf("%w: saltA must be 32 bytes", ErrBadFrame)
	}
	if mac, err = DecodeB64(h.MAC); err != nil || len(mac) != MACSize {
		return nil, nil, nil, fmt.Errorf("%w: mac must be 32 bytes", ErrBadFrame)
	}
	return clientNonce, saltA, mac, nil
}

// MarshalWelcome encodes w as a TEXT frame payload.
func MarshalWelcome(w Welcome) ([]byte, error) { return json.Marshal(w) }

// ParseWelcome strictly validates a welcome frame and returns saltN bytes.
func ParseWelcome(raw []byte) (Welcome, []byte, error) {
	var w Welcome
	if err := decodeStrictJSON(raw, &w); err != nil {
		return w, nil, err
	}
	if w.Type != "welcome" || w.V != 1 {
		return w, nil, fmt.Errorf("%w: bad welcome header", ErrBadFrame)
	}
	saltN, err := DecodeB64(w.SaltN)
	if err != nil || len(saltN) != SaltSize {
		return w, nil, fmt.Errorf("%w: saltN must be 32 bytes", ErrBadFrame)
	}
	if utf8.RuneCountInString(w.NodeName) > 200 || utf8.RuneCountInString(w.Version) > 100 {
		return w, nil, fmt.Errorf("%w: welcome text too long", ErrBadFrame)
	}
	return w, saltN, nil
}

// PingBytes and PongBytes are the exact keepalive TEXT payloads.
func PingBytes() []byte { return []byte(`{"type":"ping"}`) }
func PongBytes() []byte { return []byte(`{"type":"pong"}`) }

// ParsePing validates a ping control frame.
func ParsePing(raw []byte) error {
	var m struct {
		Type string `json:"type"`
	}
	if err := decodeStrictJSON(raw, &m); err != nil {
		return err
	}
	if m.Type != "ping" {
		return fmt.Errorf("%w: unknown control type", ErrBadFrame)
	}
	return nil
}

// ParsePong validates a pong control frame.
func ParsePong(raw []byte) error {
	var m struct {
		Type string `json:"type"`
	}
	if err := decodeStrictJSON(raw, &m); err != nil {
		return err
	}
	if m.Type != "pong" {
		return fmt.Errorf("%w: unknown control type", ErrBadFrame)
	}
	return nil
}
