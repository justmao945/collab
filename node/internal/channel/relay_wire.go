package channel

import (
	"encoding/json"
	"errors"
	"fmt"
	"unicode"
	"unicode/utf8"
)

// --- Relay control messages (Node <-> relay control socket) ---

type RegisterMessage struct {
	Type      string `json:"type"`
	V         int    `json:"v"`
	NodeNonce string `json:"nodeNonce"`
	Seal      string `json:"seal"`
}

type RegisteredMessage struct {
	Type string `json:"type"`
	V    int    `json:"v"`
	MAC  string `json:"mac"`
}

type OpenMessage struct {
	Type        string          `json:"type"`
	Conn        string          `json:"conn"`
	ServerNonce string          `json:"serverNonce"`
	Hello       json.RawMessage `json:"hello"`
}

type OpenAckMessage struct {
	Type    string          `json:"type"`
	Conn    string          `json:"conn"`
	Welcome json.RawMessage `json:"welcome"`
}

type CloseMessage struct {
	Type   string `json:"type"`
	Conn   string `json:"conn"`
	Reason string `json:"reason"`
}

// RegisterPayload is the exact sealed JSON registration plaintext; field order
// is nodeId then accessKey.
type RegisterPayload struct {
	NodeID    string `json:"nodeId"`
	AccessKey string `json:"accessKey"`
}

// ValidConnID checks relay-assigned connection ids.
func ValidConnID(id string) bool {
	if id == "" || len(id) > 255 || !utf8.ValidString(id) {
		return false
	}
	for _, r := range id {
		if unicode.IsControl(r) {
			return false
		}
	}
	return true
}

// --- Relay framing: 0xC1 || connIdLen(1) || connId || kind(1) || payload ---

// EncodeRelayFrame builds a control-socket BINARY payload for one App frame.
func EncodeRelayFrame(connID string, kind byte, payload []byte) ([]byte, error) {
	if !ValidConnID(connID) {
		return nil, errors.New("channel: invalid relay conn id")
	}
	if kind != RelayKindText && kind != RelayKindBinary {
		return nil, errors.New("channel: invalid relay frame kind")
	}
	out := make([]byte, 0, 2+len(connID)+1+len(payload))
	out = append(out, RelayFrameMagic, byte(len(connID)))
	out = append(out, connID...)
	out = append(out, kind)
	out = append(out, payload...)
	return out, nil
}

// DecodeRelayFrame parses a control-socket BINARY relay frame.
func DecodeRelayFrame(frame []byte) (connID string, kind byte, payload []byte, err error) {
	if len(frame) < 4 || frame[0] != RelayFrameMagic {
		return "", 0, nil, fmt.Errorf("%w: bad relay frame header", ErrBadFrame)
	}
	n := int(frame[1])
	if n == 0 || len(frame) < 2+n+1 {
		return "", 0, nil, fmt.Errorf("%w: truncated relay frame", ErrBadFrame)
	}
	connID = string(frame[2 : 2+n])
	if !ValidConnID(connID) {
		return "", 0, nil, fmt.Errorf("%w: invalid relay conn id", ErrBadFrame)
	}
	kind = frame[2+n]
	if kind != RelayKindText && kind != RelayKindBinary {
		return "", 0, nil, fmt.Errorf("%w: invalid relay frame kind", ErrBadFrame)
	}
	return connID, kind, frame[3+n:], nil
}

// ParseRegisterMessage validates a Node registration frame.
func ParseRegisterMessage(raw []byte) (RegisterMessage, []byte, []byte, error) {
	var m RegisterMessage
	if err := decodeStrictJSON(raw, &m); err != nil {
		return m, nil, nil, err
	}
	if m.Type != "register" || m.V != 1 {
		return m, nil, nil, fmt.Errorf("%w: bad register header", ErrBadFrame)
	}
	nonce, err := DecodeB64(m.NodeNonce)
	if err != nil || len(nonce) != ChallengeNonceSize {
		return m, nil, nil, fmt.Errorf("%w: nodeNonce must be 16 bytes", ErrBadFrame)
	}
	seal, err := DecodeB64(m.Seal)
	if err != nil || len(seal) < RegisterNonceSize {
		return m, nil, nil, fmt.Errorf("%w: invalid register seal", ErrBadFrame)
	}
	return m, nonce, seal, nil
}

// ParseRegisteredMessage validates the relay's registration confirmation.
func ParseRegisteredMessage(raw []byte) (RegisteredMessage, []byte, error) {
	var m RegisteredMessage
	if err := decodeStrictJSON(raw, &m); err != nil {
		return m, nil, err
	}
	if m.Type != "registered" || m.V != 1 {
		return m, nil, fmt.Errorf("%w: bad registered header", ErrBadFrame)
	}
	mac, err := DecodeB64(m.MAC)
	if err != nil || len(mac) != MACSize {
		return m, nil, fmt.Errorf("%w: registered mac must be 32 bytes", ErrBadFrame)
	}
	return m, mac, nil
}

// MarshalRegisterPayload builds the exact sealed JSON plaintext (nodeId then
// accessKey).
func MarshalRegisterPayload(nodeID string, accessKey []byte) ([]byte, error) {
	if !ValidNodeID(nodeID) || len(accessKey) != KeySize {
		return nil, errors.New("channel: invalid register payload")
	}
	return json.Marshal(RegisterPayload{NodeID: nodeID, AccessKey: EncodeB64(accessKey)})
}

// ParseRegisterPayload strictly decodes the sealed registration plaintext.
func ParseRegisterPayload(raw []byte) (RegisterPayload, []byte, error) {
	var p RegisterPayload
	if err := decodeStrictJSON(raw, &p); err != nil {
		return p, nil, err
	}
	if !ValidNodeID(p.NodeID) {
		return p, nil, fmt.Errorf("%w: invalid register nodeId", ErrBadFrame)
	}
	ak, err := DecodeB64(p.AccessKey)
	if err != nil || len(ak) != KeySize {
		return p, nil, fmt.Errorf("%w: invalid register accessKey", ErrBadFrame)
	}
	return p, ak, nil
}

func isJSONObject(raw []byte) bool {
	if len(raw) == 0 {
		return false
	}
	var obj map[string]json.RawMessage
	return json.Unmarshal(raw, &obj) == nil && obj != nil
}

// ParseOpenMessage validates a relay -> Node open message.
func ParseOpenMessage(raw []byte) (OpenMessage, []byte, error) {
	var m OpenMessage
	if err := decodeStrictJSON(raw, &m); err != nil {
		return m, nil, err
	}
	if m.Type != "open" || !ValidConnID(m.Conn) {
		return m, nil, fmt.Errorf("%w: bad open header", ErrBadFrame)
	}
	nonce, err := DecodeB64(m.ServerNonce)
	if err != nil || len(nonce) != ChallengeNonceSize {
		return m, nil, fmt.Errorf("%w: serverNonce must be 16 bytes", ErrBadFrame)
	}
	if !isJSONObject(m.Hello) {
		return m, nil, fmt.Errorf("%w: open hello must be an object", ErrBadFrame)
	}
	return m, nonce, nil
}

// ParseOpenAckMessage validates a Node -> relay open-ack message.
func ParseOpenAckMessage(raw []byte) (OpenAckMessage, error) {
	var m OpenAckMessage
	if err := decodeStrictJSON(raw, &m); err != nil {
		return m, err
	}
	if m.Type != "open-ack" || !ValidConnID(m.Conn) || !isJSONObject(m.Welcome) {
		return m, fmt.Errorf("%w: bad open-ack", ErrBadFrame)
	}
	return m, nil
}

// ParseCloseMessage validates a relay control close message.
func ParseCloseMessage(raw []byte) (CloseMessage, error) {
	var m CloseMessage
	if err := decodeStrictJSON(raw, &m); err != nil {
		return m, err
	}
	if m.Type != "close" || !ValidConnID(m.Conn) || len(m.Reason) > 200 {
		return m, fmt.Errorf("%w: bad close message", ErrBadFrame)
	}
	return m, nil
}
