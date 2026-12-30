// Package relay implements the content-blind public Collab relay: Node
// control registration plus App connection bridging. It never stores or
// interprets sealed frames.
package relay

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
)

// Default relay limits from the Collab sealed channel specification.
const (
	DefaultMaxNodes         = 64
	DefaultMaxAppsPerNode   = 8
	DefaultMaxConnsPerIP    = 32
	DefaultMaxTextFrame     = 64 << 10
	DefaultMaxBinaryFrame   = (8 << 20) + 64
	DefaultAppIdle          = 10 * time.Minute
	DefaultControlIdle      = 60 * time.Second
	DefaultOpenAckTimeout   = 15 * time.Second
	DefaultHandshakeTimeout = 10 * time.Second
)

// Config configures a Relay. Secret must be exactly 32 bytes.
type Config struct {
	Secret []byte

	MaxNodes           int
	MaxAppsPerNode     int
	MaxConnsPerIP      int
	MaxTextFrame       int
	MaxBinaryFrame     int
	AppIdleTimeout     time.Duration
	ControlIdleTimeout time.Duration
	OpenAckTimeout     time.Duration
	HandshakeTimeout   time.Duration

	Logf func(level, source, message string)
}

func (c *Config) applyDefaults() {
	if c.MaxNodes <= 0 {
		c.MaxNodes = DefaultMaxNodes
	}
	if c.MaxAppsPerNode <= 0 {
		c.MaxAppsPerNode = DefaultMaxAppsPerNode
	}
	if c.MaxConnsPerIP <= 0 {
		c.MaxConnsPerIP = DefaultMaxConnsPerIP
	}
	if c.MaxTextFrame <= 0 {
		c.MaxTextFrame = DefaultMaxTextFrame
	}
	if c.MaxBinaryFrame <= 0 {
		c.MaxBinaryFrame = DefaultMaxBinaryFrame
	}
	if c.AppIdleTimeout <= 0 {
		c.AppIdleTimeout = DefaultAppIdle
	}
	if c.ControlIdleTimeout <= 0 {
		c.ControlIdleTimeout = DefaultControlIdle
	}
	if c.OpenAckTimeout <= 0 {
		c.OpenAckTimeout = DefaultOpenAckTimeout
	}
	if c.HandshakeTimeout <= 0 {
		c.HandshakeTimeout = DefaultHandshakeTimeout
	}
}

// Relay is a content-blind WebSocket relay. It is an http.Handler.
type Relay struct {
	cfg Config

	mu       sync.Mutex
	nodes    map[string]*nodeEntry
	ipCounts map[string]int
	closed   bool
}

// New builds a Relay with defaults applied.
func New(cfg Config) (*Relay, error) {
	if len(cfg.Secret) != 32 {
		return nil, errors.New("relay: secret must be exactly 32 bytes")
	}
	cfg.Secret = append([]byte(nil), cfg.Secret...)
	cfg.applyDefaults()
	return &Relay{cfg: cfg, nodes: map[string]*nodeEntry{}, ipCounts: map[string]int{}}, nil
}

func (r *Relay) logf(level, source, message string) {
	if r.cfg.Logf != nil {
		r.cfg.Logf(level, source, message)
	}
}

func (r *Relay) isClosed() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.closed
}

// ServeHTTP serves GET /healthz, GET /node and GET /n/<nodeId>; everything
// else is 404.
func (r *Relay) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	if req.Method != http.MethodGet {
		http.NotFound(w, req)
		return
	}
	switch {
	case req.URL.Path == "/healthz":
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"status":"ok"}`))
	case req.URL.Path == "/node":
		r.serveControl(w, req)
	default:
		rest, ok := strings.CutPrefix(req.URL.Path, "/n/")
		if !ok || rest == "" || strings.Contains(rest, "/") {
			http.NotFound(w, req)
			return
		}
		r.serveApp(w, req, rest)
	}
}

// Close shuts down every registered control socket and App connection. It is
// idempotent.
func (r *Relay) Close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	nodes := make([]*nodeEntry, 0, len(r.nodes))
	apps := make([]*appConn, 0)
	for id, n := range r.nodes {
		delete(r.nodes, id)
		nodes = append(nodes, n)
		for _, a := range n.apps {
			a.nodeInitiated = true
			apps = append(apps, a)
		}
	}
	r.mu.Unlock()
	for _, n := range nodes {
		n.close(int(websocket.StatusGoingAway), "relay shutdown")
	}
	for _, a := range apps {
		a.stop(int(websocket.StatusGoingAway), "relay shutdown")
	}
}

func (r *Relay) newConnID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		// crypto/rand failure is unrecoverable for id safety; derive from time.
		return fmt.Sprintf("conn-%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(b[:])
}

func clientIP(remoteAddr string) string {
	host, _, err := net.SplitHostPort(remoteAddr)
	if err == nil {
		return host
	}
	return remoteAddr
}

func (r *Relay) decIPLocked(ip string) {
	if n := r.ipCounts[ip]; n <= 1 {
		delete(r.ipCounts, ip)
	} else {
		r.ipCounts[ip] = n - 1
	}
}

func acceptWS(w http.ResponseWriter, req *http.Request) (*websocket.Conn, error) {
	return websocket.Accept(w, req, &websocket.AcceptOptions{InsecureSkipVerify: true})
}

func writeWS(ws *websocket.Conn, typ websocket.MessageType, data []byte, timeout time.Duration) error {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	return ws.Write(ctx, typ, data)
}

func closeWSAsync(ws *websocket.Conn, code int, reason string) {
	go func() {
		_ = ws.Close(websocket.StatusCode(code), reason)
	}()
}

func closeWSSync(ws *websocket.Conn, code int, reason string) {
	_ = ws.Close(websocket.StatusCode(code), reason)
}

var errIdle = errors.New("relay: idle timeout")

func readWS(ws *websocket.Conn, timeout time.Duration) (websocket.MessageType, []byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	typ, data, err := ws.Read(ctx)
	if err != nil {
		if ctx.Err() != nil && errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return 0, nil, errIdle
		}
		return 0, nil, err
	}
	return typ, data, nil
}
