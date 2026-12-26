package api

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/model"
	"collab/server/internal/omp"
	"collab/server/internal/store"
	"collab/server/internal/webassets"
)

// Version is reported by the health and admin endpoints.
const Version = "0.1.0"

// Runtime holds process-level listener/data-directory values supplied at
// startup. Mutable configuration is loaded from SQLite.
type Runtime struct {
	DataDir      string
	DeviceListen string
	AdminListen  string
}

// Server wires persisted settings, SQLite projects/models/profiles/workers,
// worker runners, pairing, events, and the HTTP APIs.
type Server struct {
	runtime Runtime
	st      *store.Store

	settingsMu sync.RWMutex
	settings   config.Settings

	hub     *hub
	pairing *pairingManager

	runnersMu sync.Mutex
	runners   map[string]*omp.Runner
	createMu  sync.Mutex

	started time.Time
}

// New constructs the server and registers the store event sink.
func New(runtime Runtime, st *store.Store, settings config.Settings) *Server {
	s := &Server{
		runtime:  runtime,
		st:       st,
		settings: settings,
		hub:      newHub(),
		pairing:  newPairingManager(settings.Limits.PairingCodeTTL()),
		runners:  map[string]*omp.Runner{},
		started:  time.Now().UTC(),
	}
	st.SetEventSink(s.hub.Publish)
	return s
}

func (s *Server) currentSettings() config.Settings {
	s.settingsMu.RLock()
	defer s.settingsMu.RUnlock()
	return s.settings
}

func (s *Server) setSettings(settings config.Settings) {
	s.settingsMu.Lock()
	s.settings = settings
	s.settingsMu.Unlock()
}

func (s *Server) limits() config.LimitsConfig {
	return s.currentSettings().Limits
}

func (s *Server) maxRequestBytes() int64 {
	if n := s.limits().MaxRequestBytes; n > 0 {
		return n
	}
	return 1 << 20
}

// Log records a redacted server/admin log line without failing requests.
func (s *Server) Log(level, source, message string) {
	s.log(level, source, message)
}

func (s *Server) log(level, source, message string) {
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

var (
	reBearer = regexp.MustCompile(`(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]+`)
	reKV     = regexp.MustCompile(`(?i)\b(api[_-]?key|token|secret|password|authorization)\s*[:=]\s*["']?[^\s"'&,;]+`)
	rePrefix = regexp.MustCompile(`\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})`)
)

// redactString removes common credential shapes from logs. Secrets are never
// intentionally logged; this is defense in depth for omp stderr and errors.
func redactString(s string) string {
	s = reBearer.ReplaceAllString(s, "$1 [redacted]")
	s = reKV.ReplaceAllString(s, "$1=[redacted]")
	s = rePrefix.ReplaceAllString(s, "[redacted]")
	return s
}

type requestScope int

const (
	scopeLAN requestScope = iota
	scopeAdmin
)

// ServeHTTP is the LAN plaintext HTTP device/worker listener handler. It
// serves only /healthz and /v1/*; the Admin UI/assets and /admin/api/* are
// never available on this listener (they return 404).
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.serveHTTP(w, r, scopeLAN)
}

// AdminHandler is the loopback-only plaintext admin listener handler. It
// serves the embedded admin UI/assets, /admin/api/*, and /healthz; device and
// pairing routes return 404.
func (s *Server) AdminHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.serveHTTP(w, r, scopeAdmin)
	})
}

func (s *Server) serveHTTP(w http.ResponseWriter, r *http.Request, scope requestScope) {
	defer func() {
		if rec := recover(); rec != nil {
			s.log("error", "http", fmt.Sprintf("panic serving %s %s: %v", r.Method, r.URL.Path, rec))
			writeError(w, 500, "internal_error", "internal server error")
		}
	}()
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'")
	w.Header().Set("Cache-Control", "no-store")

	if scope == scopeAdmin && !s.adminLoopbackRemote(r) {
		writeError(w, 403, "forbidden", "admin UI and API are loopback-only")
		return
	}

	path := r.URL.Path
	if scope == scopeAdmin {
		switch {
		case path == "/healthz":
			s.handleHealthz(w, r)
		case strings.HasPrefix(path, "/admin/api/"):
			s.routeAdmin(w, r)
		case path == "/v1" || strings.HasPrefix(path, "/v1/"):
			writeError(w, 404, "not_found", "not found")
		default:
			s.serveStatic(w, r)
		}
		return
	}

	switch {
	case path == "/healthz":
		s.handleHealthz(w, r)
	case path == "/v1/pair":
		s.handlePairRoute(w, r)
	case strings.HasPrefix(path, "/v1/"):
		s.handleDeviceRoute(w, r)
	default:
		writeError(w, 404, "not_found", "not found")
	}
}

func (s *Server) handleHealthz(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" {
		writeError(w, 405, "method_not_allowed", "method not allowed")
		return
	}
	writeJSON(w, 200, map[string]any{"status": "ok", "version": Version})
}

func (s *Server) handlePairRoute(w http.ResponseWriter, r *http.Request) {
	if r.Method != "POST" {
		writeError(w, 405, "method_not_allowed", "method not allowed")
		return
	}
	s.handlePair(w, r)
}

func (s *Server) handleDeviceRoute(w http.ResponseWriter, r *http.Request) {
	dev, ok := s.authenticateDevice(r)
	if !ok {
		writeError(w, 401, "unauthorized", "missing or invalid device token")
		return
	}
	s.st.TouchDevice(dev.ID)
	s.routeDevice(w, r, dev)
}

func (s *Server) serveStatic(w http.ResponseWriter, r *http.Request) {
	if r.Method != "GET" && r.Method != "HEAD" {
		writeError(w, 405, "method_not_allowed", "method not allowed")
		return
	}
	webassets.Serve(w, r)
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
		writeError(w, 500, "internal_error", "internal server error")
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

func (s *Server) authenticateDevice(r *http.Request) (model.Device, bool) {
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

func (s *Server) adminLoopbackRemote(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func (s *Server) adminHeaderOK(r *http.Request) bool {
	return r.Header.Get("X-Collab-Admin") == "1"
}

// Shutdown stops all workers and disconnects sockets without marking idle
// sessions failed.
func (s *Server) Shutdown() {
	s.hub.CloseAll()
	s.runnersMu.Lock()
	runners := make([]*omp.Runner, 0, len(s.runners))
	for _, r := range s.runners {
		runners = append(runners, r)
	}
	s.runners = map[string]*omp.Runner{}
	s.runnersMu.Unlock()
	for _, r := range runners {
		r.StopForShutdown()
	}
}
