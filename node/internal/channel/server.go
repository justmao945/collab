package channel

import (
	"context"
	"errors"
	"net/http"
	"sync"
	"time"
)

const (
	DefaultIdleTimeout     = 10 * time.Minute
	DefaultMaxConnections  = 32
	DefaultMaxResponseBody = 8 << 20
)

// Server terminates sealed channel App connections, either directly on the
// Node LAN listener (ServeApp) or bridged from the relay (NewSession).
type Server struct {
	Key      []byte
	NodeID   string
	NodeName string
	Version  string
	Host     string
	Handler  http.Handler

	IdleTimeout      time.Duration
	MaxResponseBytes int64
	MaxConnections   int
	Logf             func(level, source, message string)

	limiterOnce sync.Once
	limiter     *Limiter
}

func (s *Server) idleTimeout() time.Duration {
	if s.IdleTimeout > 0 {
		return s.IdleTimeout
	}
	return DefaultIdleTimeout
}

func (s *Server) responseLimit() int64 {
	if s.MaxResponseBytes > 0 {
		return s.MaxResponseBytes
	}
	return DefaultMaxResponseBody
}

// Limiter returns the shared App connection limiter.
func (s *Server) Limiter() *Limiter {
	s.limiterOnce.Do(func() { s.limiter = NewLimiter(s.MaxConnections) })
	return s.limiter
}

// AccessKey derives the channel access key used in hello MACs and relay
// registration.
func (s *Server) AccessKey() ([]byte, error) { return DeriveAccessKey(s.Key) }

// VerifyHello checks a parsed hello against nonce (the challenge nonce bytes)
// and this server's nodeId/key. It returns ErrWrongNode for nodeId mismatch and
// ErrAuth for MAC failure.
func (s *Server) VerifyHello(nonce []byte, h Hello) error {
	if len(nonce) != ChallengeNonceSize {
		return ErrBadFrame
	}
	if !ValidNodeID(h.NodeID) {
		return ErrBadFrame
	}
	clientNonce, _, mac, err := HelloFields(h)
	if err != nil {
		return err
	}
	if h.NodeID != s.NodeID {
		return ErrWrongNode
	}
	accessKey, err := s.AccessKey()
	if err != nil {
		return err
	}
	expected, err := HelloMAC(accessKey, nonce, clientNonce)
	if err != nil {
		return err
	}
	if !VerifyMAC(mac, expected) {
		return ErrAuth
	}
	return nil
}

// ServeApp performs the full challenge/hello/welcome handshake on a freshly
// accepted LAN WebSocket connection, then serves sealed requests.
func (s *Server) ServeApp(ctx context.Context, conn Conn) error {
	if !s.Limiter().Acquire() {
		_ = conn.Close(CloseTooManyConnection, "too many connections")
		return &CloseError{Code: CloseTooManyConnection, Reason: "too many connections"}
	}
	defer s.Limiter().Release()
	conn.SetReadLimit(MaxSealedFrameBytes + (1 << 20))

	challenge, nonce, err := NewChallenge()
	if err != nil {
		return failClose(conn, CloseBadFrame, "challenge failed")
	}
	raw, err := MarshalChallenge(challenge)
	if err != nil {
		return failClose(conn, CloseBadFrame, "challenge failed")
	}
	if err := conn.Write(ctx, MessageText, raw); err != nil {
		return err
	}
	typ, data, err := readIdle(ctx, conn, s.idleTimeout())
	if err != nil {
		return triageRead(ctx, conn, err)
	}
	if typ != MessageText {
		return failClose(conn, CloseBadFrame, "expected hello")
	}
	if len(data) > MaxTextControlBytes {
		return failClose(conn, CloseFrameTooLarge, "control frame too large")
	}
	hello, err := ParseHello(data)
	if err != nil {
		return failClose(conn, CloseBadFrame, "bad hello")
	}
	if hello.NodeID != s.NodeID {
		return failClose(conn, CloseUnknownNode, "unknown node")
	}
	if err := s.VerifyHello(nonce, hello); err != nil {
		code := CloseAuthFailed
		if errors.Is(err, ErrWrongNode) {
			code = CloseUnknownNode
		}
		return failClose(conn, code, "authentication failed")
	}
	_, saltA, _, err := HelloFields(hello)
	if err != nil {
		return failClose(conn, CloseBadFrame, "bad hello")
	}
	sess, welcome, err := s.NewSession(saltA)
	if err != nil {
		return err
	}
	rawWelcome, err := MarshalWelcome(welcome)
	if err != nil {
		return err
	}
	if err := conn.Write(ctx, MessageText, rawWelcome); err != nil {
		return err
	}
	return sess.Serve(ctx, conn)
}

// NewSession derives the per-connection key from saltA and a fresh saltN and
// returns the session and welcome message.
func (s *Server) NewSession(saltA []byte) (*ServerSession, Welcome, error) {
	if len(saltA) != SaltSize {
		return nil, Welcome{}, ErrBadFrame
	}
	saltN, err := RandomBytes(SaltSize)
	if err != nil {
		return nil, Welcome{}, err
	}
	connKey, err := DeriveConnKey(s.Key, saltA, saltN)
	if err != nil {
		return nil, Welcome{}, err
	}
	welcome := Welcome{
		Type: "welcome", V: 1, SaltN: EncodeB64(saltN),
		NodeName: s.NodeName, Version: s.Version,
	}
	return &ServerSession{server: s, connKey: connKey}, welcome, nil
}

// ServerSession serves sealed requests on an already-authenticated connection
// (with the welcome already delivered through a relay open-ack).
type ServerSession struct {
	server  *Server
	connKey []byte
	host    string
}

type hostContextKey struct{}

// WithHost overrides the Host used for requests executed on a connection.
func WithHost(ctx context.Context, host string) context.Context {
	return context.WithValue(ctx, hostContextKey{}, host)
}

func hostFromContext(ctx context.Context) string {
	if h, ok := ctx.Value(hostContextKey{}).(string); ok {
		return h
	}
	return ""
}

type sessionState struct {
	mu       sync.Mutex
	writeMu  sync.Mutex
	inFlight map[string]bool
}

func (st *sessionState) reserve(id string) bool {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.inFlight[id] {
		return false
	}
	st.inFlight[id] = true
	return true
}

func (st *sessionState) release(id string) {
	st.mu.Lock()
	delete(st.inFlight, id)
	st.mu.Unlock()
}

// Serve runs the sealed frame loop until the connection closes, a protocol
// violation triggers a close, or ctx is cancelled.
func (ss *ServerSession) Serve(ctx context.Context, conn Conn) error {
	conn.SetReadLimit(MaxSealedFrameBytes + (1 << 20))
	sealer, err := NewSealer(ss.connKey, DirNodeToApp)
	if err != nil {
		return err
	}
	opener, err := NewOpener(ss.connKey, DirAppToNode)
	if err != nil {
		return err
	}
	host := hostFromContext(ctx)
	if host == "" {
		host = ss.server.Host
	}
	sessCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	wg := sync.WaitGroup{}
	defer wg.Wait()
	state := &sessionState{inFlight: map[string]bool{}}

	for {
		typ, data, err := readIdle(sessCtx, conn, ss.server.idleTimeout())
		if err != nil {
			return triageRead(ctx, conn, err)
		}
		switch typ {
		case MessageText:
			if len(data) > MaxTextControlBytes {
				return failClose(conn, CloseFrameTooLarge, "control frame too large")
			}
			if err := ParsePing(data); err != nil {
				return failClose(conn, CloseBadFrame, "bad control frame")
			}
			state.writeMu.Lock()
			werr := conn.Write(sessCtx, MessageText, PongBytes())
			state.writeMu.Unlock()
			if werr != nil {
				return werr
			}
		case MessageBinary:
			if len(data) > MaxSealedFrameBytes {
				return failClose(conn, CloseFrameTooLarge, "frame too large")
			}
			pt, err := opener.Open(data)
			if err != nil {
				code := CloseCryptoFailed
				if errors.Is(err, ErrFrameTooLarge) {
					code = CloseFrameTooLarge
				}
				return failClose(conn, code, "sealed frame rejected")
			}
			req, err := DecodeRequest(pt)
			if err != nil {
				return failClose(conn, CloseBadFrame, "bad request frame")
			}
			if !state.reserve(req.ID) {
				return failClose(conn, CloseBadFrame, "duplicate request id")
			}
			wg.Add(1)
			go func(req Request) {
				defer wg.Done()
				defer state.release(req.ID)
				ss.execute(sessCtx, conn, state, sealer, host, req)
			}(req)
		default:
			return failClose(conn, CloseBadFrame, "unexpected frame type")
		}
	}
}

func (ss *ServerSession) execute(ctx context.Context, conn Conn, state *sessionState, sealer *Sealer, host string, req Request) {
	resp := ss.runRequest(ctx, host, req)
	raw, err := EncodeResponse(resp)
	if err != nil {
		raw = errorResponseJSON(req.ID, http.StatusInternalServerError, "internal_error", "failed to encode response")
	}
	state.writeMu.Lock()
	defer state.writeMu.Unlock()
	frame, err := sealer.Seal(raw)
	if err != nil {
		return
	}
	if len(frame) > MaxSealedFrameBytes {
		raw = errorResponseJSON(req.ID, http.StatusInternalServerError, "internal_error", "response too large")
		frame, err = sealer.Seal(raw)
		if err != nil || len(frame) > MaxSealedFrameBytes {
			return
		}
	}
	_ = conn.Write(ctx, MessageBinary, frame)
}

func failClose(conn Conn, code int, reason string) error {
	_ = conn.Close(code, reason)
	return &CloseError{Code: code, Reason: reason}
}

func readIdle(ctx context.Context, conn Conn, idle time.Duration) (MessageType, []byte, error) {
	rctx, cancel := context.WithTimeout(ctx, idle)
	defer cancel()
	typ, data, err := conn.Read(rctx)
	if err != nil && ctx.Err() == nil && errors.Is(rctx.Err(), context.DeadlineExceeded) {
		return 0, nil, context.DeadlineExceeded
	}
	return typ, data, err
}

func triageRead(parent context.Context, conn Conn, err error) error {
	if parent.Err() != nil {
		_ = conn.Close(1001, "shutdown")
		return parent.Err()
	}
	if errors.Is(err, context.DeadlineExceeded) {
		_ = conn.Close(1000, "idle")
		return &CloseError{Code: 1000, Reason: "idle"}
	}
	return err
}
