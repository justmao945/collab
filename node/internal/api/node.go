package api

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"

	"collab/node/internal/agent"
	"collab/node/internal/config"
	"collab/node/internal/mcp"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/redact"
	"collab/node/internal/store"
)

const Version = "0.1.0"

// Runtime holds process-level values supplied at startup.
type Runtime struct {
	Streamer provider.Streamer
}

// Node wires the file-backed Store, native Worker runtime, and sealed-channel
// /v1 handler. It has no event hub, WebSocket, control socket, or config write
// endpoints.
type Node struct {
	st         *store.Store
	settings   config.Settings
	started    time.Time
	supervisor *agent.Supervisor
	createMu   sync.Mutex
	ompRoles   *ompRoleCache
	mcpMgr     *mcp.Manager
	resources  *resourceCache
}

func New(runtime Runtime, st *store.Store, settings config.Settings) *Node {
	cfg := st.Config()
	if settings.Limits.MaxRequestBytes == 0 {
		settings.Limits = config.DefaultLimits()
	}
	if settings.Agents == nil && cfg.Agents != nil {
		settings.Agents = config.CopyAgentsConfig(cfg.Agents)
	}
	if settings.Omp == nil && cfg.Omp != nil {
		omp := *cfg.Omp
		settings.Omp = &omp
	}
	streamer := runtime.Streamer
	if streamer == nil {
		streamer = provider.NewWithKeyLookup(func(providerID string) (string, error) {
			key, ok := st.ProviderKey(providerID)
			if !ok {
				return "", nil
			}
			return key, nil
		}, nil)
	}
	n := &Node{st: st, settings: settings, started: time.Now().UTC(), resources: newResourceCache()}
	if path, err := config.ResolveOmpBinary(settings.Omp); err == nil {
		n.ompRoles = newOmpRoleCache(agent.ExecOmpRoleResolver{Binary: path}, ompRoleCacheTTL, ompRoleResolveTimeout)
	}
	n.supervisor = agent.NewSupervisor(st, streamer, n.currentSettings, n.log)
	n.mcpMgr = mcp.New(cfg.MCP, st.CanonicalDataDir(), n.log)
	n.supervisor.SetMCPManager(n.mcpMgr)
	return n
}

func (s *Node) currentSettings() config.Settings { return s.settings }

func (s *Node) limits() config.LimitsConfig { return s.settings.Limits }

func (s *Node) maxRequestBytes() int64 {
	if n := s.limits().MaxRequestBytes; n > 0 {
		return n
	}
	return 1 << 20
}

func (s *Node) RecoverWorkers() error { return s.supervisor.Recover() }

func (s *Node) Shutdown() {
	s.supervisor.Shutdown()
	if s.mcpMgr != nil {
		s.mcpMgr.Shutdown()
	}
}

// Log records a redacted, bounded diagnostic line via the shared daily file.
func (s *Node) Log(level, source, message string) {
	s.log(level, source, message)
}

func (s *Node) log(level, source, message string) {
	msg := redact.Bounded(message, 1000)
	msg = strings.Join(strings.Fields(msg), " ")
	s.st.AddLog(level, source, msg)
	if level == "error" || level == "warning" {
		log.Printf("[%s] %s: %s", level, source, msg)
	}
}

func redactString(value string) string { return redact.String(value) }

// ServeHTTP serves only /healthz, POST /v1/pair, and authenticated /v1/*.
func (s *Node) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	defer func() {
		if rec := recover(); rec != nil {
			s.log("error", "http", "request handler panic")
			writeError(w, 500, "internal_error", "internal error")
		}
	}()
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'self'; base-uri 'none'; frame-ancestors 'none'")
	w.Header().Set("Cache-Control", "no-store")
	path := r.URL.Path
	switch {
	case path == "/healthz":
		if r.Method != http.MethodGet {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		writeJSON(w, 200, map[string]any{"status": "ok", "version": Version})
	case path == "/v1/pair":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handlePair(w, r)
	case path == "/v1" || strings.HasPrefix(path, "/v1/"):
		s.handleDeviceRoute(w, r)
	default:
		writeError(w, 404, "not_found", "not found")
	}
}

type pairRequest struct {
	NodeID     string `json:"nodeId"`
	Code       string `json:"code"`
	DeviceName string `json:"deviceName"`
}

func (s *Node) handlePair(w http.ResponseWriter, r *http.Request) {
	var req pairRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.NodeID = strings.TrimSpace(req.NodeID)
	req.Code = strings.TrimSpace(req.Code)
	req.DeviceName = strings.TrimSpace(req.DeviceName)
	if req.NodeID == "" || req.Code == "" || len(req.Code) > 256 {
		writeError(w, 400, "invalid_request", "nodeId and code are required")
		return
	}
	if req.DeviceName == "" || len([]rune(req.DeviceName)) > 100 {
		writeError(w, 400, "invalid_request", "deviceName must be 1-100 characters")
		return
	}
	deviceID, token, err := s.st.ConsumePairing(req.NodeID, req.Code, req.DeviceName)
	if err != nil {
		switch {
		case errors.Is(err, store.ErrInvalidPairing):
			writeError(w, 401, "invalid_pairing_code", "pairing code is invalid, expired, or already used")
		case errors.Is(err, store.ErrLimit):
			writeError(w, 409, "device_limit_reached", "device limit reached")
		default:
			s.log("error", "pairing", "pairing failed")
			writeError(w, 500, "internal_error", "pairing failed")
		}
		return
	}
	s.log("info", "pairing", "device paired: "+deviceID)
	writeJSON(w, 200, map[string]any{
		"nodeId": s.st.NodeID(), "nodeName": s.st.NodeName(),
		"deviceId": deviceID, "deviceToken": token,
	})
}

func (s *Node) handleDeviceRoute(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticateDevice(r)
	if !ok {
		writeError(w, 401, "unauthorized", "missing or invalid device token")
		return
	}
	s.st.TouchDevice(dev.ID)
	s.routeDevice(w, r)
}

func (s *Node) authenticateDevice(r *http.Request) (model.Device, bool) {
	h := strings.TrimSpace(r.Header.Get("Authorization"))
	if h == "" {
		return model.Device{}, false
	}
	parts := strings.Fields(h)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") || parts[1] == "" {
		return model.Device{}, false
	}
	sum := sha256.Sum256([]byte(parts[1]))
	dev, err := s.st.FindActiveDeviceByTokenHash(hex.EncodeToString(sum[:]))
	if err != nil {
		return model.Device{}, false
	}
	return dev, true
}

func (s *Node) routeDevice(w http.ResponseWriter, r *http.Request) {
	path := r.URL.Path
	switch path {
	case "/v1/node":
		if r.Method != http.MethodGet {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		writeJSON(w, 200, map[string]any{
			"nodeId": s.st.NodeID(), "nodeName": s.st.NodeName(),
			"version": Version, "startedAt": s.started.Format(time.RFC3339),
		})
	case "/v1/projects":
		if r.Method != http.MethodGet {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListProjects(w, r)
	case "/v1/project/list":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectList(w, r)
	case "/v1/project/read":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectReadRoute(w, r)
	case "/v1/project/search":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectSearch(w, r)
	case "/v1/project/grep":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectGrep(w, r)
	case "/v1/project/glob":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectGlob(w, r)
	case "/v1/project/git":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectGit(w, r)
	case "/v1/resources/list":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleResourcesList(w, r)
	case "/v1/resources/content":
		if r.Method != http.MethodPost {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleResourcesContent(w, r)
	case "/v1/agents":
		if r.Method != http.MethodGet {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListAgents(w, r)
	case "/v1/providers":
		if r.Method != http.MethodGet {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListProviders(w, r)
	case "/v1/workers":
		switch r.Method {
		case http.MethodGet:
			s.handleListWorkers(w, r)
		case http.MethodPost:
			s.handleCreateWorker(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	default:
		if strings.HasPrefix(path, "/v1/agents/") {
			rest := strings.TrimPrefix(path, "/v1/agents/")
			if rest == "" || strings.Contains(rest, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if r.Method != http.MethodGet {
				writeError(w, 405, "method_not_allowed", "method not allowed")
				return
			}
			s.handleGetAgent(w, r, rest)
			return
		}
		const prefix = "/v1/workers/"
		if strings.HasPrefix(path, prefix) {
			rest := strings.TrimPrefix(path, prefix)
			parts := strings.Split(rest, "/")
			if parts[0] == "" || len(parts) > 2 {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if len(parts) == 1 {
				if r.Method != http.MethodGet {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				s.handleGetWorker(w, r, parts[0])
				return
			}
			if parts[1] == "result" {
				if r.Method != http.MethodGet {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				s.handleWorkerResult(w, r, parts[0])
				return
			}
			if r.Method != http.MethodPost {
				writeError(w, 405, "method_not_allowed", "method not allowed")
				return
			}
			switch parts[1] {
			case "steer":
				s.handleSteerWorker(w, r, parts[0])
			case "abort":
				s.handleAbortWorker(w, r, parts[0])
			default:
				writeError(w, 404, "not_found", "not found")
			}
			return
		}
		writeError(w, 404, "not_found", "not found")
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		http.Error(w, `{"error":{"code":"internal_error","message":"failed to encode response"}}`, 500)
		return
	}
	writeRawJSON(w, status, body)
}

func writeRawJSON(w http.ResponseWriter, status int, body []byte) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

func decodeStrict(r *http.Request, dst any, maxBytes int64) error {
	if maxBytes <= 0 {
		maxBytes = 1 << 20
	}
	r.Body = http.MaxBytesReader(nil, r.Body, maxBytes)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	var extra any
	err := dec.Decode(&extra)
	if errors.Is(err, io.EOF) {
		return nil
	}
	if err == nil {
		return errors.New("unexpected trailing JSON data")
	}
	return err
}

func decodeErrorStatus(err error) (int, string, string) {
	var maxErr *http.MaxBytesError
	if errors.As(err, &maxErr) {
		return 413, "request_too_large", "request body is too large"
	}
	return 400, "invalid_request", "invalid JSON request body"
}
