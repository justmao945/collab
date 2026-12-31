package mcp

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"

	"collab/node/internal/config"
)

const (
	mcpCooldown       = 30 * time.Second
	maxGlobalCalls    = 16
	maxServerCalls    = 4
	defaultCallTimout = 120 * time.Second
)

type resolvedConfig struct {
	ID        string            `json:"id"`
	Type      string            `json:"type"`
	Command   string            `json:"command,omitempty"`
	Args      []string          `json:"args,omitempty"`
	Env       map[string]string `json:"env,omitempty"`
	Cwd       string            `json:"cwd,omitempty"`
	URL       string            `json:"url,omitempty"`
	Headers   map[string]string `json:"headers,omitempty"`
	TimeoutMs int               `json:"timeoutMs"`
}

type serverDigest struct {
	ID         string `json:"id"`
	ConfigHash string `json:"configHash"`
}

type serverState struct {
	cfg config.MCPServerConfig
	sem chan struct{}

	ensureMu sync.Mutex

	mu            sync.Mutex
	conn          transport
	tools         []RawTool
	toolsReady    bool
	resolvedHash  string
	redactor      *Redactor
	cooldownUntil time.Time
	lastPhase     string
}

// Manager owns all MCP server connections for one Node process. Servers start
// lazily on the first native Worker whose tier allowlist includes them and are
// shared across Workers.
type Manager struct {
	dataDir   string
	logf      func(level, source, message string)
	lookupEnv func(string) (string, bool)
	now       func() time.Time
	globalSem chan struct{}

	mu       sync.Mutex
	states   map[string]*serverState
	shutting bool
}

// New constructs a manager from validated config only; it starts no servers.
func New(cfg *config.MCPConfig, dataDir string, logf func(level, source, message string)) *Manager {
	if logf == nil {
		logf = func(string, string, string) {}
	}
	m := &Manager{
		dataDir:   dataDir,
		logf:      logf,
		lookupEnv: os.LookupEnv,
		now:       time.Now,
		globalSem: make(chan struct{}, maxGlobalCalls),
		states:    map[string]*serverState{},
	}
	copied := config.CopyMCPConfig(cfg)
	if copied != nil {
		for _, s := range copied.Servers {
			cp := s
			m.states[s.ID] = &serverState{cfg: cp, sem: make(chan struct{}, maxServerCalls)}
		}
	}
	return m
}

// Ensure connects (if needed), initializes, lists tools for every enabled
// server in ids order, and returns the validated catalog plus config digest.
func (m *Manager) Ensure(ctx context.Context, ids []string) (Catalog, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	catalog := Catalog{Servers: make([]ServerCatalog, 0, len(ids))}
	digests := make([]serverDigest, 0, len(ids))
	for _, id := range ids {
		st := m.state(id)
		if st == nil {
			return Catalog{}, &ServerError{ID: id, Phase: PhaseConnect}
		}
		if !st.cfg.IsEnabled() {
			continue
		}
		tools, hash, err := m.ensureServer(ctx, st)
		if err != nil {
			return Catalog{}, err
		}
		catalog.Servers = append(catalog.Servers, ServerCatalog{ID: id, Tools: tools})
		digests = append(digests, serverDigest{ID: id, ConfigHash: hash})
	}
	catalog.ConfigHash = hashDigests(digests)
	return catalog, nil
}

func (m *Manager) state(id string) *serverState {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.states[id]
}

func (m *Manager) isShuttingDown() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.shutting
}

func (m *Manager) ensureServer(ctx context.Context, st *serverState) ([]RawTool, string, error) {
	st.ensureMu.Lock()
	defer st.ensureMu.Unlock()
	if m.isShuttingDown() {
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseConnect}
	}
	st.mu.Lock()
	if st.conn != nil && st.toolsReady && st.conn.Healthy() {
		tools, hash := st.tools, st.resolvedHash
		st.mu.Unlock()
		return tools, hash, nil
	}
	old := st.conn
	st.conn = nil
	st.toolsReady = false
	if m.now().Before(st.cooldownUntil) {
		phase := st.lastPhase
		if phase == "" {
			phase = PhaseConnect
		}
		st.mu.Unlock()
		if old != nil {
			old.Close()
		}
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: phase}
	}
	st.mu.Unlock()
	if old != nil {
		old.Close()
	}
	if err := ctx.Err(); err != nil {
		return nil, "", err
	}
	rc, redactor, err := m.resolveServer(st.cfg)
	if err != nil {
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		m.recordFailure(st, PhaseConnect, err, nil)
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseConnect}
	}
	hash := hashResolved(rc)
	tr, err := m.newTransport(rc, redactor)
	if err != nil {
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		m.recordFailure(st, PhaseConnect, err, redactor)
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseConnect}
	}
	if err := m.initialize(ctx, tr); err != nil {
		tr.Close()
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		m.recordFailure(st, PhaseInitialize, err, redactor)
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseInitialize}
	}
	tools, err := listServerTools(ctx, tr, st.cfg.ID, redactor, m.logf)
	if err != nil {
		tr.Close()
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		m.recordFailure(st, PhaseToolsList, err, redactor)
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseToolsList}
	}
	if m.isShuttingDown() {
		tr.Close()
		return nil, "", &ServerError{ID: st.cfg.ID, Phase: PhaseConnect}
	}
	st.mu.Lock()
	st.conn = tr
	st.tools = tools
	st.toolsReady = true
	st.resolvedHash = hash
	st.redactor = redactor
	st.cooldownUntil = time.Time{}
	st.lastPhase = ""
	st.mu.Unlock()
	m.logf("info", "mcp", fmt.Sprintf("server %s connected (%d tools)", st.cfg.ID, len(tools)))
	return tools, hash, nil
}

func (m *Manager) initialize(ctx context.Context, tr transport) error {
	params := map[string]any{
		"protocolVersion": clientProtocolVersion,
		"capabilities":    map[string]any{},
		"clientInfo":      map[string]any{"name": "collab-node", "version": "0.1.0"},
	}
	raw, err := tr.Call(ctx, "initialize", params)
	if err != nil {
		return err
	}
	var result struct {
		ProtocolVersion string `json:"protocolVersion"`
	}
	if err := json.Unmarshal(raw, &result); err != nil || !allowedProtocolVersions[result.ProtocolVersion] {
		return errors.New("unsupported protocol version")
	}
	if setter, ok := tr.(protocolVersionSetter); ok {
		setter.SetProtocolVersion(result.ProtocolVersion)
	}
	return tr.Notify(ctx, "notifications/initialized", nil)
}

func (m *Manager) newTransport(rc resolvedConfig, redactor *Redactor) (transport, error) {
	if rc.Type == "stdio" {
		timeout := time.Duration(rc.TimeoutMs) * time.Millisecond
		return startStdioTransport(rc.ID, rc.Command, rc.Args, rc.Env, rc.Cwd, timeout, redactor, m.logf)
	}
	return newHTTPTransport(rc, redactor, m.logf), nil
}

func (m *Manager) resolveServer(cfg config.MCPServerConfig) (resolvedConfig, *Redactor, error) {
	rc := resolvedConfig{ID: cfg.ID, Type: cfg.Type, TimeoutMs: cfg.TimeoutMillis()}
	if rc.TimeoutMs <= 0 {
		rc.TimeoutMs = config.DefaultMCPTimeoutMs
	}
	lookup := m.lookupEnv
	if lookup == nil {
		lookup = os.LookupEnv
	}
	secrets := make([]string, 0)
	expand := func(raw string) (string, error) {
		val, refs, err := expandTemplate(raw, lookup)
		if err != nil {
			return "", err
		}
		secrets = append(secrets, refs...)
		return val, nil
	}
	if cfg.Type == "stdio" {
		command, err := expand(cfg.Command)
		if err != nil {
			return rc, nil, err
		}
		if strings.TrimSpace(command) == "" || strings.ContainsRune(command, 0) || len(command) > config.MaxMCPCommandBytes {
			return rc, nil, errors.New("resolved command is invalid")
		}
		rc.Command = command
		if len(cfg.Args) > 64 {
			return rc, nil, errors.New("resolved args are invalid")
		}
		totalArgs := 0
		for _, arg := range cfg.Args {
			val, err := expand(arg)
			if err != nil {
				return rc, nil, err
			}
			if strings.ContainsRune(val, 0) || len(val) > config.MaxMCPCommandBytes {
				return rc, nil, errors.New("resolved arg is invalid")
			}
			totalArgs += len(val)
			rc.Args = append(rc.Args, val)
		}
		if totalArgs > config.MaxMCPArgsTotal {
			return rc, nil, errors.New("resolved args exceed size limit")
		}
		if len(cfg.Env) > config.MaxMCPEnvEntries {
			return rc, nil, errors.New("resolved env exceeds entry limit")
		}
		if cfg.Env != nil {
			rc.Env = make(map[string]string, len(cfg.Env))
			for name, value := range cfg.Env {
				if !templateVarPattern.MatchString(name) {
					return rc, nil, errors.New("resolved env name is invalid")
				}
				val, err := expand(value)
				if err != nil {
					return rc, nil, err
				}
				if len(val) > config.MaxMCPValueBytes || strings.ContainsRune(val, 0) {
					return rc, nil, errors.New("resolved env value is invalid")
				}
				rc.Env[name] = val
				secrets = append(secrets, val)
			}
		}
		cwdRaw, err := expand(cfg.Cwd)
		if err != nil {
			return rc, nil, err
		}
		if strings.ContainsRune(cwdRaw, 0) {
			return rc, nil, errors.New("resolved cwd is invalid")
		}
		cwd, err := m.prepareStdioCwd(cfg.ID, cwdRaw)
		if err != nil {
			return rc, nil, err
		}
		rc.Cwd = cwd
	} else {
		urlRaw, err := expand(cfg.URL)
		if err != nil {
			return rc, nil, err
		}
		if strings.ContainsAny(urlRaw, "\r\n\x00") {
			return rc, nil, errors.New("resolved url is invalid")
		}
		if err := validateResolvedURL(urlRaw); err != nil {
			return rc, nil, err
		}
		rc.URL = urlRaw
		if len(cfg.Headers) > config.MaxMCPHeaderEntries {
			return rc, nil, errors.New("resolved headers exceed limit")
		}
		if cfg.Headers != nil {
			rc.Headers = make(map[string]string, len(cfg.Headers))
			for name, value := range cfg.Headers {
				val, err := expand(value)
				if err != nil {
					return rc, nil, err
				}
				if len(val) > config.MaxMCPValueBytes || strings.ContainsAny(val, "\r\n\x00") {
					return rc, nil, errors.New("resolved header value is invalid")
				}
				rc.Headers[name] = val
				secrets = append(secrets, val)
			}
		}
	}
	return rc, NewRedactor(secrets), nil
}

func (m *Manager) CallTool(ctx context.Context, serverID, rawTool string, args json.RawMessage) CallResult {
	if ctx == nil {
		ctx = context.Background()
	}
	st := m.state(serverID)
	if st == nil {
		return CallResult{Content: "MCP server is not available", IsError: true}
	}
	st.mu.Lock()
	conn := st.conn
	redactor := st.redactor
	ready := st.toolsReady
	st.mu.Unlock()
	if conn == nil || !ready || !conn.Healthy() {
		return modelErrorResult(redactor, errors.New("MCP server is not connected"))
	}
	trimmed := bytes.TrimSpace(args)
	if len(trimmed) == 0 {
		trimmed = []byte("{}")
	}
	if len(trimmed) > maxCallArgsBytes {
		return modelErrorResult(redactor, errors.New("MCP tool arguments exceed the 65536 byte limit"))
	}
	var object map[string]json.RawMessage
	if err := json.Unmarshal(trimmed, &object); err != nil || object == nil {
		return modelErrorResult(redactor, errors.New("MCP tool arguments must be a JSON object"))
	}
	if !acquireSem(ctx, m.globalSem) {
		return modelErrorResult(redactor, errors.New("MCP tool call cancelled"))
	}
	defer func() { <-m.globalSem }()
	if !acquireSem(ctx, st.sem) {
		return modelErrorResult(redactor, errors.New("MCP tool call cancelled"))
	}
	defer func() { <-st.sem }()
	timeout := time.Duration(st.cfg.TimeoutMillis()) * time.Millisecond
	if timeout <= 0 {
		timeout = defaultCallTimout
	}
	callCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	params := map[string]any{"name": rawTool, "arguments": json.RawMessage(trimmed)}
	raw, err := conn.Call(callCtx, "tools/call", params)
	if err != nil {
		if ctx.Err() != nil {
			return modelErrorResult(redactor, errors.New("MCP tool call cancelled"))
		}
		if errors.Is(err, context.DeadlineExceeded) {
			return modelErrorResult(redactor, errors.New("MCP tool call timed out"))
		}
		if !conn.Healthy() {
			st.mu.Lock()
			if st.conn == conn {
				st.conn = nil
				st.toolsReady = false
			}
			st.mu.Unlock()
		}
		return modelErrorResult(redactor, err)
	}
	res, err := parseCallToolResult(raw, redactor)
	if err != nil {
		return modelErrorResult(redactor, err)
	}
	return res
}

func acquireSem(ctx context.Context, ch chan struct{}) bool {
	select {
	case ch <- struct{}{}:
		return true
	case <-ctx.Done():
		return false
	}
}

// Shutdown closes every live MCP transport and waits for process groups to
// stop (stdio transports use SIGTERM, 5s grace, then SIGKILL).
func (m *Manager) Shutdown() {
	m.mu.Lock()
	if m.shutting {
		m.mu.Unlock()
		return
	}
	m.shutting = true
	states := make([]*serverState, 0, len(m.states))
	for _, st := range m.states {
		states = append(states, st)
	}
	m.mu.Unlock()
	var wg sync.WaitGroup
	for _, st := range states {
		st.mu.Lock()
		conn := st.conn
		st.conn = nil
		st.toolsReady = false
		st.mu.Unlock()
		if conn != nil {
			wg.Add(1)
			go func(t transport) {
				defer wg.Done()
				t.Close()
			}(conn)
		}
	}
	wg.Wait()
}

func hashResolved(rc resolvedConfig) string {
	raw, _ := json.Marshal(rc)
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

func hashDigests(digests []serverDigest) string {
	raw, _ := json.Marshal(digests)
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}
