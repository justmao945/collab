package mcp

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
	"unicode/utf8"
)

const (
	clientProtocolVersion = "2025-06-18"
	maxRPCResponseBytes   = 1 << 20
	maxToolsListBytes     = 512 << 10
	maxToolsListPages     = 8
	maxServerTools        = 256
	MaxWorkerMCPTools     = 64
	maxToolSchemaBytes    = 16 << 10
	maxToolDescription    = 1024
	maxCallArgsBytes      = 64 << 10
	maxResultTextBytes    = 64 << 10
	maxErrorTextBytes     = 4 << 10
	maxToolCallTimeoutMs  = 600000
	cooldownDurationMs    = 30000
)

var allowedProtocolVersions = map[string]bool{
	"2024-11-05": true,
	"2025-03-26": true,
	"2025-06-18": true,
	"2025-11-25": true,
}

// ServerError is the bounded Worker-facing failure containing only a server
// id and phase. Detailed causes stay in redacted logs.
type ServerError struct {
	ID    string
	Phase string
}

func (e *ServerError) Error() string {
	return fmt.Sprintf("mcp server %q failed during %s", e.ID, e.Phase)
}

const (
	PhaseConnect    = "connect"
	PhaseInitialize = "initialize"
	PhaseToolsList  = "tools/list"
)

type rpcError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *rpcError) Error() string {
	if e == nil {
		return "json-rpc error"
	}
	if e.Message == "" {
		return fmt.Sprintf("json-rpc error %d", e.Code)
	}
	return e.Message
}

type rpcEnvelope struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *rpcError       `json:"error,omitempty"`
}

type rpcRequestEnvelope struct {
	JSONRPC string `json:"jsonrpc"`
	ID      int64  `json:"id"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

type rpcNotificationEnvelope struct {
	JSONRPC string `json:"jsonrpc"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

func encodeRequest(id int64, method string, params any) ([]byte, error) {
	return json.Marshal(rpcRequestEnvelope{JSONRPC: "2.0", ID: id, Method: method, Params: params})
}

func encodeNotification(method string, params any) ([]byte, error) {
	return json.Marshal(rpcNotificationEnvelope{JSONRPC: "2.0", Method: method, Params: params})
}

func responseIDMatches(raw json.RawMessage, id int64) bool {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return false
	}
	var v any
	if err := json.Unmarshal(trimmed, &v); err != nil {
		return false
	}
	switch n := v.(type) {
	case float64:
		return int64(n) == id
	case string:
		return n == fmt.Sprintf("%d", id)
	default:
		return false
	}
}

func decodeRPCEnvelope(raw []byte) (rpcEnvelope, error) {
	var env rpcEnvelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return env, errors.New("invalid JSON-RPC message")
	}
	return env, nil
}

func rpcIDInt64(raw json.RawMessage) (int64, bool) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return 0, false
	}
	var id int64
	if err := json.Unmarshal(trimmed, &id); err == nil {
		return id, true
	}
	var s string
	if err := json.Unmarshal(trimmed, &s); err == nil {
		var n int64
		if _, err := fmt.Sscanf(s, "%d", &n); err == nil && fmt.Sprintf("%d", n) == s {
			return n, true
		}
	}
	return 0, false
}

func readLineLimited(r *bufio.Reader, max int) ([]byte, error) {
	var out []byte
	for {
		chunk, err := r.ReadSlice('\n')
		out = append(out, chunk...)
		if len(out) > max {
			return nil, errors.New("MCP message exceeds size limit")
		}
		if err == nil {
			return out, nil
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if errors.Is(err, io.EOF) && len(out) > 0 {
			return out, nil
		}
		return nil, err
	}
}

// ToolName maps a server id and raw MCP tool name to the model-visible tool
// name mcp__<sanitized_server>_<sanitized_tool>, hashed when over 64 bytes.
func ToolName(serverID, rawTool string) string {
	name := "mcp__" + sanitizeToolComponent(serverID) + "_" + sanitizeToolComponent(rawTool)
	if len(name) <= 64 {
		return name
	}
	sum := sha256.Sum256([]byte(serverID + "\x00" + rawTool))
	return name[:55] + "_" + hex.EncodeToString(sum[:])[:8]
}

func sanitizeToolComponent(s string) string {
	var b strings.Builder
	lastUnderscore := false
	for _, r := range strings.ToLower(s) {
		allowed := (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9')
		if allowed {
			b.WriteRune(r)
			lastUnderscore = false
			continue
		}
		if !lastUnderscore {
			b.WriteByte('_')
			lastUnderscore = true
		}
	}
	return b.String()
}

func truncateMarked(s string, max int) string {
	if len(s) <= max {
		return s
	}
	const marker = "\n[truncated]"
	if max <= len(marker) {
		cut := max
		for cut > 0 && !utf8.RuneStart(s[cut]) {
			cut--
		}
		return s[:cut]
	}
	cut := max - len(marker)
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + marker
}

func validateResolvedURL(raw string) error {
	if raw == "" || len(raw) > 2048 || strings.Contains(raw, "#") || strings.ContainsAny(raw, "\r\n\x00") {
		return errors.New("invalid url")
	}
	u, err := parseURL(raw)
	if err != nil {
		return errors.New("invalid url")
	}
	if u.Host == "" || u.Hostname() == "" || u.User != nil || u.Fragment != "" {
		return errors.New("invalid url")
	}
	if u.Scheme != "https" && !(u.Scheme == "http" && isLoopbackHost(u.Hostname())) {
		return errors.New("url must be https or loopback http")
	}
	return nil
}
