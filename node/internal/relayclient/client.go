// Package relayclient implements the Node's outbound control connection to the
// public Collab relay: sealed node registration, keepalive, reconnect backoff,
// and bridging relay-opened App connections into channel.Server sessions.
package relayclient

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"sync"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
	"collab/node/internal/redact"
)

var errRelayAuth = errors.New("relay authentication failed")

// Config configures a relay control client.
type Config struct {
	URL    string
	Secret []byte
	NodeID string
	Server *channel.Server

	Logf               func(level, source, message string)
	BackoffBase        time.Duration
	BackoffMax         time.Duration
	PingInterval       time.Duration
	ControlIdleTimeout time.Duration
	DialTimeout        time.Duration
	HandshakeTimeout   time.Duration
}

// Client maintains the Node's relay control connection.
type Client struct {
	cfg        Config
	controlURL string

	stateMu sync.Mutex
	state   string
}

// New validates cfg and builds a relay control client.
func New(cfg Config) (*Client, error) {
	if len(cfg.Secret) != 32 {
		return nil, errors.New("relayclient: secret must be exactly 32 bytes")
	}
	if cfg.Server == nil {
		return nil, errors.New("relayclient: channel server is required")
	}
	if len(cfg.Server.Key) != 32 {
		return nil, errors.New("relayclient: channel key must be 32 bytes")
	}
	if !channel.ValidNodeID(cfg.Server.NodeID) {
		return nil, errors.New("relayclient: invalid nodeId")
	}
	if cfg.NodeID == "" {
		cfg.NodeID = cfg.Server.NodeID
	} else if cfg.NodeID != cfg.Server.NodeID {
		return nil, errors.New("relayclient: nodeId does not match channel server")
	}
	u, err := url.Parse(cfg.URL)
	if err != nil {
		return nil, fmt.Errorf("relayclient: invalid relay url: %w", err)
	}
	if u.Scheme != "ws" || u.Host == "" || u.Opaque != "" || u.User != nil ||
		u.Path != "" || u.RawPath != "" || u.RawQuery != "" || u.Fragment != "" {
		return nil, errors.New("relayclient: relay url must be ws://HOST:PORT with no path, query, fragment, or userinfo")
	}
	host, port, err := net.SplitHostPort(u.Host)
	if err != nil || host == "" || port == "" {
		return nil, errors.New("relayclient: relay url must include host:port")
	}
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 {
		return nil, errors.New("relayclient: relay url port is invalid")
	}
	cfg.Secret = append([]byte(nil), cfg.Secret...)
	if cfg.BackoffBase <= 0 {
		cfg.BackoffBase = time.Second
	}
	if cfg.BackoffMax <= 0 {
		cfg.BackoffMax = 60 * time.Second
	}
	if cfg.BackoffMax < cfg.BackoffBase {
		cfg.BackoffMax = cfg.BackoffBase
	}
	if cfg.PingInterval <= 0 {
		cfg.PingInterval = 20 * time.Second
	}
	if cfg.ControlIdleTimeout <= 0 {
		cfg.ControlIdleTimeout = 60 * time.Second
	}
	if cfg.DialTimeout <= 0 {
		cfg.DialTimeout = 10 * time.Second
	}
	if cfg.HandshakeTimeout <= 0 {
		cfg.HandshakeTimeout = 10 * time.Second
	}
	return &Client{cfg: cfg, controlURL: "ws://" + u.Host + "/node"}, nil
}

func (c *Client) logf(level, source, message string) {
	if c.cfg.Logf != nil {
		c.cfg.Logf(level, source, redact.Message(message, 500))
	}
}

func (c *Client) setState(state, message, level string) {
	c.stateMu.Lock()
	changed := c.state != state
	c.state = state
	c.stateMu.Unlock()
	if changed && message != "" {
		c.logf(level, "relay", message)
	}
}

// Run connects and keeps the control connection alive until ctx is cancelled.
// Relay failures are non-fatal to the rest of the Node.
func (c *Client) Run(ctx context.Context) {
	backoff := c.cfg.BackoffBase
	for {
		if ctx.Err() != nil {
			c.setState("", "", "")
			return
		}
		registered, err := c.runOnce(ctx)
		if ctx.Err() != nil {
			c.setState("", "", "")
			return
		}
		if errors.Is(err, errRelayAuth) {
			c.setState("down", "", "")
			c.logf("warning", "relay", "relay authentication failed")
		} else if registered {
			c.setState("down", "relay disconnected: "+errText(err), "warning")
			backoff = c.cfg.BackoffBase
		} else {
			c.setState("down", "relay unavailable: "+errText(err), "warning")
		}
		if !sleepCtx(ctx, backoff) {
			return
		}
		backoff *= 2
		if backoff > c.cfg.BackoffMax {
			backoff = c.cfg.BackoffMax
		}
	}
}

func errText(err error) string {
	if err == nil {
		return "connection closed"
	}
	return err.Error()
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func (c *Client) runOnce(ctx context.Context) (bool, error) {
	dctx, dcancel := context.WithTimeout(ctx, c.cfg.DialTimeout)
	ws, _, err := websocket.Dial(dctx, c.controlURL, nil)
	dcancel()
	if err != nil {
		return false, fmt.Errorf("dial: %w", err)
	}
	ws.SetReadLimit(int64(channel.MaxBinaryPayloadBytes) + 1024)
	cc := newControlConn(ctx, ws)
	if err := c.register(cc); err != nil {
		cc.closeNow()
		return false, err
	}
	c.setState("up", "relay connected", "info")
	err = c.controlLoop(cc)
	cc.closeNow()
	return true, err
}

func (c *Client) register(cc *controlConn) error {
	rawChallenge, err := readControlText(cc, c.cfg.HandshakeTimeout)
	if err != nil {
		return fmt.Errorf("challenge: %w", err)
	}
	_, challengeNonce, err := channel.ParseChallenge(rawChallenge)
	if err != nil {
		return err
	}
	nodeNonce, err := channel.RandomBytes(channel.ChallengeNonceSize)
	if err != nil {
		return err
	}
	regKey, err := channel.DeriveRegKey(c.cfg.Secret, challengeNonce)
	if err != nil {
		return err
	}
	accessKey, err := c.cfg.Server.AccessKey()
	if err != nil {
		return err
	}
	payload, err := channel.MarshalRegisterPayload(c.cfg.NodeID, accessKey)
	if err != nil {
		return err
	}
	regNonce, err := channel.RandomBytes(channel.RegisterNonceSize)
	if err != nil {
		return err
	}
	seal, err := channel.SealRegister(regKey, regNonce, payload)
	if err != nil {
		return err
	}
	raw, err := json.Marshal(channel.RegisterMessage{
		Type: "register", V: 1, NodeNonce: channel.EncodeB64(nodeNonce), Seal: channel.EncodeB64(seal),
	})
	if err != nil {
		return err
	}
	if err := cc.write(context.Background(), websocket.MessageText, raw, c.cfg.HandshakeTimeout); err != nil {
		return err
	}
	rawRegistered, err := readControlText(cc, c.cfg.HandshakeTimeout)
	if err != nil {
		return fmt.Errorf("registered: %w", err)
	}
	_, mac, err := channel.ParseRegisteredMessage(rawRegistered)
	if err != nil {
		return err
	}
	expected := channel.RegisterMAC(c.cfg.Secret, nodeNonce)
	if !channel.VerifyMAC(mac, expected) {
		return errRelayAuth
	}
	return nil
}

func readControlText(cc *controlConn, timeout time.Duration) ([]byte, error) {
	typ, data, err := readControlFrame(cc, timeout)
	if err != nil {
		return nil, err
	}
	if typ != websocket.MessageText {
		return nil, channel.ErrBadFrame
	}
	if len(data) > channel.MaxTextControlBytes {
		return nil, channel.ErrFrameTooLarge
	}
	return data, nil
}

func readControlFrame(cc *controlConn, timeout time.Duration) (websocket.MessageType, []byte, error) {
	rctx, cancel := context.WithTimeout(cc.ctx, timeout)
	defer cancel()
	typ, data, err := cc.ws.Read(rctx)
	if err != nil {
		if cc.ctx.Err() == nil && errors.Is(rctx.Err(), context.DeadlineExceeded) {
			return 0, nil, errors.New("relay control timeout")
		}
		return 0, nil, err
	}
	return typ, data, nil
}

type controlConn struct {
	ws        *websocket.Conn
	ctx       context.Context
	cancel    context.CancelFunc
	writeMu   sync.Mutex
	done      chan struct{}
	closeOnce sync.Once
}

func newControlConn(parent context.Context, ws *websocket.Conn) *controlConn {
	ctx, cancel := context.WithCancel(parent)
	return &controlConn{ws: ws, ctx: ctx, cancel: cancel, done: make(chan struct{})}
}

func (cc *controlConn) write(ctx context.Context, typ websocket.MessageType, data []byte, timeout time.Duration) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	cc.writeMu.Lock()
	defer cc.writeMu.Unlock()
	select {
	case <-cc.done:
		return channel.ErrClosed
	default:
	}
	wctx, cancel := context.WithTimeout(cc.ctx, timeout)
	defer cancel()
	return cc.ws.Write(wctx, typ, data)
}

func (cc *controlConn) closeNow() {
	cc.closeOnce.Do(func() {
		cc.cancel()
		close(cc.done)
		_ = cc.ws.CloseNow()
	})
}

func (c *Client) pingLoop(cc *controlConn, stop <-chan struct{}) {
	t := time.NewTicker(c.cfg.PingInterval)
	defer t.Stop()
	for {
		select {
		case <-stop:
			return
		case <-cc.done:
			return
		case <-t.C:
			if err := cc.write(context.Background(), websocket.MessageText, channel.PingBytes(), 10*time.Second); err != nil {
				cc.closeNow()
				return
			}
		}
	}
}

func (c *Client) controlLoop(cc *controlConn) error {
	sessions := newSessionSet()
	defer sessions.closeAll()
	stopPing := make(chan struct{})
	defer close(stopPing)
	go c.pingLoop(cc, stopPing)
	for {
		typ, data, err := readControlFrame(cc, c.cfg.ControlIdleTimeout)
		if err != nil {
			if cc.ctx.Err() != nil {
				return cc.ctx.Err()
			}
			return err
		}
		switch typ {
		case websocket.MessageText:
			if len(data) > channel.MaxTextControlBytes {
				return channel.ErrFrameTooLarge
			}
			if err := c.handleControlText(cc, sessions, data); err != nil {
				return err
			}
		case websocket.MessageBinary:
			if len(data) > channel.MaxBinaryPayloadBytes+1024 {
				return channel.ErrFrameTooLarge
			}
			if err := c.handleControlBinary(sessions, data); err != nil {
				return err
			}
		default:
			return channel.ErrBadFrame
		}
	}
}

func (c *Client) handleControlText(cc *controlConn, sessions *sessionSet, data []byte) error {
	typ, err := channel.ControlType(data)
	if err != nil {
		return err
	}
	switch typ {
	case "pong":
		return channel.ParsePong(data)
	case "ping":
		if err := channel.ParsePing(data); err != nil {
			return err
		}
		return cc.write(context.Background(), websocket.MessageText, channel.PongBytes(), 10*time.Second)
	case "open":
		msg, serverNonce, err := channel.ParseOpenMessage(data)
		if err != nil {
			return err
		}
		return c.handleOpen(cc, sessions, msg, serverNonce)
	case "close":
		msg, err := channel.ParseCloseMessage(data)
		if err != nil {
			return err
		}
		if bc := sessions.remove(msg.Conn); bc != nil {
			bc.closeFromRelay()
		}
		return nil
	default:
		return fmt.Errorf("relayclient: unknown control type %q", typ)
	}
}

func (c *Client) handleOpen(cc *controlConn, sessions *sessionSet, msg channel.OpenMessage, serverNonce []byte) error {
	reject := func(reason string) error {
		raw, err := json.Marshal(channel.CloseMessage{Type: "close", Conn: msg.Conn, Reason: reason})
		if err != nil {
			return err
		}
		return cc.write(context.Background(), websocket.MessageText, raw, 10*time.Second)
	}
	hello, err := channel.ParseHello(msg.Hello)
	if err != nil {
		return reject("auth")
	}
	if err := c.cfg.Server.VerifyHello(serverNonce, hello); err != nil {
		return reject("auth")
	}
	_, saltA, _, err := channel.HelloFields(hello)
	if err != nil {
		return reject("auth")
	}
	if !c.cfg.Server.Limiter().Acquire() {
		return reject("4429")
	}
	sess, welcome, err := c.cfg.Server.NewSession(saltA)
	if err != nil {
		c.cfg.Server.Limiter().Release()
		return reject("4500")
	}
	welcomeRaw, err := channel.MarshalWelcome(welcome)
	if err != nil {
		c.cfg.Server.Limiter().Release()
		return reject("4500")
	}
	bc := newBridgeConn(msg.Conn, cc)
	sessions.add(bc)
	ackRaw, err := json.Marshal(channel.OpenAckMessage{
		Type: "open-ack", Conn: msg.Conn, Welcome: json.RawMessage(welcomeRaw),
	})
	if err == nil {
		err = cc.write(context.Background(), websocket.MessageText, ackRaw, 10*time.Second)
	}
	if err != nil {
		sessions.remove(msg.Conn)
		bc.closeFromRelay()
		c.cfg.Server.Limiter().Release()
		return err
	}
	go func() {
		defer c.cfg.Server.Limiter().Release()
		defer sessions.remove(msg.Conn)
		serr := sess.Serve(cc.ctx, bc)
		if bc.relay.Load() || bc.closed.Load() {
			return
		}
		code := channel.ErrorCode(serr)
		if code == 0 {
			code = int(websocket.StatusNormalClosure)
		}
		raw, err := json.Marshal(channel.CloseMessage{
			Type: "close", Conn: msg.Conn, Reason: channel.CloseReason(code, ""),
		})
		if err != nil {
			return
		}
		_ = cc.write(context.Background(), websocket.MessageText, raw, 5*time.Second)
	}()
	return nil
}

func (c *Client) handleControlBinary(sessions *sessionSet, data []byte) error {
	connID, kind, payload, err := channel.DecodeRelayFrame(data)
	if err != nil {
		return err
	}
	if len(payload) > channel.MaxBinaryPayloadBytes {
		return channel.ErrFrameTooLarge
	}
	bc := sessions.get(connID)
	if bc == nil {
		return nil
	}
	msgType := channel.MessageText
	if kind == channel.RelayKindBinary {
		msgType = channel.MessageBinary
	} else if kind != channel.RelayKindText {
		return channel.ErrBadFrame
	}
	bc.push(bridgeMsg{typ: msgType, payload: payload})
	return nil
}
