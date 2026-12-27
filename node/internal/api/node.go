package api

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"

	"collab/node/internal/agent"
	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/redact"
	"collab/node/internal/store"
)

// Version is reported by the health endpoint.
const Version = "0.1.0"

// Runtime holds process-level listener/data-directory values supplied at
// startup. Mutable configuration is loaded from SQLite.
type Runtime struct {
	DataDir      string
	DeviceListen string
	// Streamer is an optional test/fixture injection point. Production uses
	// the allowlisted provider client backed by encrypted SQLite credentials.
	Streamer provider.Streamer
}

// Node wires persisted settings, SQLite projects/models/profiles/workers,
// native Worker runtimes, pairing, events, and the device HTTP APIs.
type Node struct {
	runtime Runtime
	st      *store.Store

	settingsMu sync.RWMutex
	settings   config.Settings

	hub     *hub
	pairing *pairingManager

	supervisor *agent.Supervisor
	createMu   sync.Mutex

	started time.Time
}

// RecoverWorkers reconciles durable queued/running Workers before the listener
// starts accepting requests. Callers run store.PlanWorkerRecovery first.
func (s *Node) RecoverWorkers() error {
	return s.supervisor.Recover()
}

// New constructs the node and registers the store event sink.
func New(runtime Runtime, st *store.Store, settings config.Settings) *Node {
	streamer := runtime.Streamer
	if streamer == nil {
		streamer = provider.NewWithKeyLookup(storeProviderKeyLookup(st), nil)
	}
	s := &Node{
		runtime:  runtime,
		st:       st,
		settings: settings,
		hub:      newHub(),
		pairing:  newPairingManager(settings.Limits.PairingCodeTTL()),
		started:  time.Now().UTC(),
	}
	s.supervisor = agent.NewSupervisor(st, streamer, s.currentSettings, s.log)
	st.SetEventSink(s.hub.Publish)
	return s
}

func (s *Node) currentSettings() config.Settings {
	s.settingsMu.RLock()
	defer s.settingsMu.RUnlock()
	return s.settings
}

func (s *Node) setSettings(settings config.Settings) {
	s.settingsMu.Lock()
	s.settings = settings
	s.settingsMu.Unlock()
}

func (s *Node) limits() config.LimitsConfig {
	return s.currentSettings().Limits
}

func (s *Node) maxRequestBytes() int64 {
	if n := s.limits().MaxRequestBytes; n > 0 {
		return n
	}
	return 1 << 20
}

// Log records a redacted node log line without failing requests.
func (s *Node) Log(level, source, message string) {
	s.log(level, source, message)
}

func (s *Node) log(level, source, message string) {
	msg := redactString(message)
	msg = strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' {
			return ' '
		}
		return r
	}, msg)
	if len(msg) > 4000 {
		msg = msg[:4000] + "…"
	}
	s.st.AddLog(level, source, msg)
	if level == "error" || level == "warning" {
		log.Printf("[%s] %s: %s", level, source, msg)
	}
}

// redactString removes common credential shapes from logs. Secrets are never
// intentionally logged; this is defense in depth for provider/tool errors.
func redactString(s string) string {
	return redact.String(s)
}

// ServeHTTP is the LAN plaintext HTTP device/worker listener handler. It serves
// /healthz, /v1/pair, and authenticated /v1/* routes; everything else is 404.
func (s *Node) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	defer func() {
		if rec := recover(); rec != nil {
			s.log("error", "http", fmt.Sprintf("panic serving %s %s: %v", r.Method, r.URL.Path, rec))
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
		s.handleHealthz(w, r)
	case path == "/v1/pair":
		s.handlePairRoute(w, r)
	case path == "/v1" || strings.HasPrefix(path, "/v1/"):
		s.handleDeviceRoute(w, r)
	default:
		writeError(w, 404, "not_found", "not found")
	}
}

func (s *Node) handleHealthz(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" {
		writeError(w, 405, "method_not_allowed", "method not allowed")
		return
	}
	writeJSON(w, 200, map[string]any{"status": "ok", "version": Version})
}

func (s *Node) handlePairRoute(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		writeError(w, 405, "method_not_allowed", "method not allowed")
		return
	}
	s.handlePair(w, r)
}

func (s *Node) handleDeviceRoute(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticateDevice(r)
	if !ok {
		writeError(w, 401, "unauthorized", "missing or invalid device token")
		return
	}
	s.st.TouchDevice(dev.ID)
	s.routeDevice(w, r, dev)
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

func writeErrFromStore(w http.ResponseWriter, err error, what string) {
	switch {
	case errors.Is(err, store.ErrNotFound):
		writeError(w, 404, what+"_not_found", what+" not found")
	case errors.Is(err, store.ErrRevisionConflict):
		writeError(w, 409, "revision_conflict", what+" revision is stale")
	case errors.Is(err, store.ErrArchived):
		writeError(w, 409, "profile_archived", "profile is archived")
	case errors.Is(err, store.ErrSlugConflict):
		writeError(w, 409, "slug_conflict", "profile slug already exists")
	case errors.Is(err, store.ErrNameConflict):
		writeError(w, 409, what+"_name_conflict", what+" name already exists")
	case errors.Is(err, store.ErrExists):
		writeError(w, 409, what+"_exists", what+" already exists")
	case errors.Is(err, store.ErrInUse):
		writeError(w, 409, what+"_in_use", what+" is still in use")
	case errors.Is(err, store.ErrLimit):
		writeError(w, 409, what+"_limit_reached", what+" limit reached")
	default:
		writeError(w, 500, "internal_error", "internal error")
	}
}

func decodeBody(r *http.Request, dst any, maxBytes int64) error {
	if maxBytes <= 0 {
		maxBytes = 1 << 20
	}
	r.Body = http.MaxBytesReader(nil, r.Body, maxBytes)
	dec := json.NewDecoder(r.Body)
	if err := dec.Decode(dst); err != nil {
		return err
	}
	if err := ensureEOF(dec); err != nil {
		return err
	}
	return nil
}

func ensureEOF(dec *json.Decoder) error {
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

// Shutdown disconnects sockets and gracefully stops native Workers, cancelling
// in-flight provider/tool work while preserving durable resumable queued and
// running state for startup recovery.
func (s *Node) Shutdown() {
	s.hub.CloseAll()
	s.supervisor.Shutdown()
}
