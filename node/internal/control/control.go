// Package control implements the private Unix-domain socket used by the
// collab-node CLI to request a fresh pairing QR from a running Node. The local
// control socket is not part of the trusted-LAN /v1 HTTP API and exposes only
// fresh pairing-code creation to the current OS user.
package control

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"syscall"
	"time"
)

const (
	// SocketFileName is the local control socket created under the node dataDir.
	SocketFileName = "control.sock"
	// PairingPath is the only endpoint served on the local control socket.
	PairingPath = "/pairing"
	// DefaultTimeout bounds a QR client request to the running Node.
	DefaultTimeout = 5 * time.Second
)

// SocketPath returns the local control socket path for dataDir.
func SocketPath(dataDir string) string {
	return filepath.Join(dataDir, SocketFileName)
}

// Pairing is the fresh pairing data returned by the local control endpoint.
// It contains only the one-time pairing code and QR rendering, never device
// tokens or provider credentials.
type Pairing struct {
	Code      string    `json:"code"`
	ExpiresAt time.Time `json:"expiresAt"`
	Payload   string    `json:"payload"`
	QR        string    `json:"qr"`
}

// Server serves only POST /pairing over a private Unix-domain socket.
type Server struct {
	listener      *net.UnixListener
	httpServer    *http.Server
	path          string
	owner         os.FileInfo
	createPairing func() (Pairing, error)
	removeOnce    sync.Once
}

// Listen prepares dataDir's control socket path and binds a private Unix socket
// with mode 0600. It refuses to unlink non-socket paths and refuses to hijack a
// live Node; a stale socket left by a crash is removed before binding.
func Listen(dataDir string, createPairing func() (Pairing, error)) (*Server, error) {
	path := SocketPath(dataDir)
	if err := prepareSocketPath(path); err != nil {
		return nil, err
	}
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		return nil, fmt.Errorf("listen on local control socket %s: %w", path, err)
	}
	ln.SetUnlinkOnClose(false)
	if err := os.Chmod(path, 0o600); err != nil {
		_ = ln.Close()
		removeSocketFile(path)
		return nil, fmt.Errorf("set local control socket permissions %s: %w", path, err)
	}
	owner, err := os.Lstat(path)
	if err != nil {
		_ = ln.Close()
		removeSocketFile(path)
		return nil, fmt.Errorf("inspect local control socket %s: %w", path, err)
	}
	s := &Server{
		listener:      ln,
		path:          path,
		owner:         owner,
		createPairing: createPairing,
	}
	s.httpServer = &http.Server{
		Handler:           http.HandlerFunc(s.handle),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		IdleTimeout:       30 * time.Second,
		MaxHeaderBytes:    16 << 10,
	}
	return s, nil
}

// Path returns the bound local control socket path.
func (s *Server) Path() string {
	return s.path
}

// Serve accepts local control requests until shutdown or listener failure.
func (s *Server) Serve() error {
	return s.httpServer.Serve(s.listener)
}

// Shutdown gracefully stops the local control listener and removes the socket.
func (s *Server) Shutdown(ctx context.Context) error {
	err := s.httpServer.Shutdown(ctx)
	if cerr := s.listener.Close(); err == nil && cerr != nil && !errors.Is(cerr, net.ErrClosed) {
		err = cerr
	}
	s.removeSocket()
	return err
}

// Close immediately stops the local control listener and removes the socket.
func (s *Server) Close() error {
	err := s.httpServer.Close()
	if cerr := s.listener.Close(); err == nil && cerr != nil && !errors.Is(cerr, net.ErrClosed) {
		err = cerr
	}
	s.removeSocket()
	return err
}

func (s *Server) handle(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.URL.Path != PairingPath {
		writeError(w, http.StatusNotFound, "not_found", "not found")
		return
	}
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, "method_not_allowed", "method not allowed")
		return
	}
	pairing, err := s.createPairing()
	if err != nil {
		writeError(w, http.StatusInternalServerError, "internal_error", "failed to create pairing code")
		return
	}
	writeJSON(w, http.StatusOK, pairing)
}

func (s *Server) removeSocket() {
	s.removeOnce.Do(func() {
		if s.owner == nil {
			return
		}
		info, err := os.Lstat(s.path)
		if err != nil || info.Mode()&os.ModeSocket == 0 || !os.SameFile(s.owner, info) {
			return
		}
		_ = os.Remove(s.path)
	})
}

func prepareSocketPath(path string) error {
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("inspect local control socket %s: %w", path, err)
	}
	if info.Mode()&os.ModeSocket == 0 {
		return fmt.Errorf("local control path %s exists and is not a socket; refusing to remove it", path)
	}
	conn, err := net.DialTimeout("unix", path, 500*time.Millisecond)
	if err == nil {
		_ = conn.Close()
		return fmt.Errorf("another collab-node is already listening on local control socket %s", path)
	}
	if errors.Is(err, syscall.ECONNREFUSED) {
		// Re-check before removing so a same-user replacement file is never unlinked.
		info, lerr := os.Lstat(path)
		if errors.Is(lerr, os.ErrNotExist) {
			return nil
		}
		if lerr != nil {
			return fmt.Errorf("inspect stale local control socket %s: %w", path, lerr)
		}
		if info.Mode()&os.ModeSocket == 0 {
			return fmt.Errorf("local control path %s is no longer a socket; refusing to remove it", path)
		}
		if rerr := os.Remove(path); rerr != nil && !errors.Is(rerr, os.ErrNotExist) {
			return fmt.Errorf("remove stale local control socket %s: %w", path, rerr)
		}
		return nil
	}
	if errors.Is(err, os.ErrNotExist) || errors.Is(err, syscall.ENOENT) {
		return nil
	}
	return fmt.Errorf("local control socket %s exists but could not be verified as stale: %w", path, err)
}

func removeSocketFile(path string) {
	info, err := os.Lstat(path)
	if err == nil && info.Mode()&os.ModeSocket != 0 {
		_ = os.Remove(path)
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		http.Error(w, `{"error":{"code":"internal_error","message":"failed to encode response"}}`, http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_, _ = w.Write(body)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

// Client requests fresh pairing codes from a running Node over its local
// control socket.
type Client struct {
	DataDir string
	Timeout time.Duration
}

// NewClient constructs a local control client with the default request timeout.
func NewClient(dataDir string) *Client {
	return &Client{DataDir: dataDir, Timeout: DefaultTimeout}
}

// CreatePairing requests a fresh one-time pairing code and QR from the running
// Node. The request is bounded and returns actionable errors when no live Node
// is listening for dataDir.
func (c *Client) CreatePairing(ctx context.Context) (Pairing, error) {
	path := SocketPath(c.DataDir)
	timeout := c.Timeout
	if timeout <= 0 {
		timeout = DefaultTimeout
	}
	transport := &http.Transport{
		Proxy:               nil,
		DisableCompression:  true,
		MaxIdleConns:        1,
		MaxIdleConnsPerHost: 1,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			dialer := &net.Dialer{Timeout: 2 * time.Second}
			return dialer.DialContext(ctx, "unix", path)
		},
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport, Timeout: timeout}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://localhost"+PairingPath, nil)
	if err != nil {
		return Pairing{}, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return Pairing{}, controlClientError(path, err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return Pairing{}, fmt.Errorf("read local control response from %s: %w", path, err)
	}
	if resp.StatusCode != http.StatusOK {
		return Pairing{}, controlStatusError(resp.StatusCode, body)
	}
	var pairing Pairing
	if err := json.Unmarshal(body, &pairing); err != nil {
		return Pairing{}, fmt.Errorf("decode local control response from %s: %w", path, err)
	}
	if pairing.QR == "" {
		return Pairing{}, fmt.Errorf("local control response from %s did not contain a pairing QR", path)
	}
	return pairing, nil
}

func controlClientError(path string, err error) error {
	var netErr net.Error
	switch {
	case errors.Is(err, os.ErrNotExist) || errors.Is(err, syscall.ENOENT):
		return fmt.Errorf("collab-node is not running (local control socket %s not found); start `collab-node serve` first", path)
	case errors.Is(err, syscall.ECONNREFUSED):
		return fmt.Errorf("collab-node is not running (local control socket %s is stale); start `collab-node serve` first", path)
	case errors.Is(err, context.DeadlineExceeded) || errors.Is(err, os.ErrDeadlineExceeded) || (errors.As(err, &netErr) && netErr.Timeout()):
		return fmt.Errorf("timed out waiting for collab-node at local control socket %s; is `collab-node serve` running?", path)
	default:
		return fmt.Errorf("contact collab-node at local control socket %s: %w", path, err)
	}
}

func controlStatusError(status int, body []byte) error {
	var envelope struct {
		Error struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"error"`
	}
	if err := json.Unmarshal(body, &envelope); err == nil && envelope.Error.Message != "" {
		return fmt.Errorf("local control request failed (%d %s): %s", status, envelope.Error.Code, envelope.Error.Message)
	}
	return fmt.Errorf("local control request failed with HTTP %d", status)
}
