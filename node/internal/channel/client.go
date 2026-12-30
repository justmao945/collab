package channel

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"sync"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/idgen"
)

// ClientOption configures a sealed channel client.
type ClientOption func(*clientConfig)

type clientConfig struct {
	pingInterval time.Duration
}

// WithPingInterval overrides the 30s App keepalive interval. A non-positive
// interval disables client pings (tests).
func WithPingInterval(d time.Duration) ClientOption {
	return func(c *clientConfig) { c.pingInterval = d }
}

// Client is the App-side sealed channel connection (used by tests and smoke
// tooling). It supports concurrent requests correlated by id.
type Client struct {
	conn     Conn
	sealer   *Sealer
	opener   *Opener
	nodeName string
	version  string

	ctx    context.Context
	cancel context.CancelFunc
	done   chan struct{}

	writeMu      sync.Mutex
	pingInterval time.Duration

	pendingMu sync.Mutex
	pending   map[string]chan Response

	finishOnce sync.Once
	errMu      sync.Mutex
	err        error
	closeOnce  sync.Once
}

// Dial connects to ws://HOST:PORT/n/<nodeId> and performs the sealed channel
// challenge/hello/welcome handshake with key (32 bytes).
func Dial(ctx context.Context, baseURL, nodeID string, key []byte, opts ...ClientOption) (*Client, error) {
	if len(key) != KeySize {
		return nil, errors.New("channel: key must be 32 bytes")
	}
	if !ValidNodeID(nodeID) {
		return nil, errors.New("channel: invalid nodeId")
	}
	endpoint, err := clientEndpoint(baseURL, nodeID)
	if err != nil {
		return nil, err
	}
	cfg := clientConfig{pingInterval: 30 * time.Second}
	for _, opt := range opts {
		if opt != nil {
			opt(&cfg)
		}
	}
	ws, _, err := websocket.Dial(ctx, endpoint, nil)
	if err != nil {
		return nil, fmt.Errorf("channel: dial: %w", err)
	}
	conn := WrapWebSocket(ws)
	conn.SetReadLimit(MaxSealedFrameBytes + (1 << 20))

	raw, err := readHandshakeText(ctx, conn)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	_, nonce, err := ParseChallenge(raw)
	if err != nil {
		_ = conn.Close(CloseBadFrame, "bad challenge")
		return nil, err
	}
	clientNonce, err := RandomBytes(ClientNonceSize)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	saltA, err := RandomBytes(SaltSize)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	accessKey, err := DeriveAccessKey(key)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	mac, err := HelloMAC(accessKey, nonce, clientNonce)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	helloRaw, err := MarshalHello(Hello{
		Type: "hello", V: 1, NodeID: nodeID,
		ClientNonce: EncodeB64(clientNonce), SaltA: EncodeB64(saltA), MAC: EncodeB64(mac),
	})
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	if err := conn.Write(ctx, MessageText, helloRaw); err != nil {
		closeNow(conn)
		return nil, err
	}
	raw, err = readHandshakeText(ctx, conn)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	welcome, saltN, err := ParseWelcome(raw)
	if err != nil {
		_ = conn.Close(CloseBadFrame, "bad welcome")
		return nil, err
	}
	connKey, err := DeriveConnKey(key, saltA, saltN)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	sealer, err := NewSealer(connKey, DirAppToNode)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	opener, err := NewOpener(connKey, DirNodeToApp)
	if err != nil {
		closeNow(conn)
		return nil, err
	}
	cctx, cancel := context.WithCancel(context.Background())
	c := &Client{
		conn: conn, sealer: sealer, opener: opener, nodeName: welcome.NodeName, version: welcome.Version,
		ctx: cctx, cancel: cancel, done: make(chan struct{}),
		pingInterval: cfg.pingInterval, pending: map[string]chan Response{},
	}
	go c.readLoop()
	if cfg.pingInterval > 0 {
		go c.pingLoop()
	}
	return c, nil
}

func clientEndpoint(baseURL, nodeID string) (string, error) {
	u, err := url.Parse(baseURL)
	if err != nil {
		return "", fmt.Errorf("channel: invalid endpoint: %w", err)
	}
	if u.Scheme != "ws" || u.Host == "" || u.Opaque != "" || u.User != nil ||
		(u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.Fragment != "" {
		return "", errors.New("channel: endpoint must be ws://HOST:PORT with no path, query, fragment, or userinfo")
	}
	return "ws://" + u.Host + "/n/" + url.PathEscape(nodeID), nil
}

func readHandshakeText(ctx context.Context, conn Conn) ([]byte, error) {
	typ, data, err := conn.Read(ctx)
	if err != nil {
		return nil, err
	}
	if typ != MessageText {
		_ = conn.Close(CloseBadFrame, "expected text control")
		return nil, &CloseError{Code: CloseBadFrame, Reason: "expected text control"}
	}
	if len(data) > MaxTextControlBytes {
		_ = conn.Close(CloseFrameTooLarge, "control frame too large")
		return nil, &CloseError{Code: CloseFrameTooLarge, Reason: "control frame too large"}
	}
	return data, nil
}

func closeNow(conn Conn) {
	if c, ok := conn.(interface{ CloseNow() error }); ok {
		_ = c.CloseNow()
		return
	}
	_ = conn.Close(1000, "")
}

// NodeName returns the node name supplied in welcome.
func (c *Client) NodeName() string { return c.nodeName }

// Version returns the node version supplied in welcome.
func (c *Client) Version() string { return c.version }

// Done is closed when the connection is closed or fails.
func (c *Client) Done() <-chan struct{} { return c.done }

// Err returns the terminal connection error, if any.
func (c *Client) Err() error {
	c.errMu.Lock()
	defer c.errMu.Unlock()
	return c.err
}

func (c *Client) finish(err error) {
	if err == nil {
		err = ErrClosed
	}
	c.finishOnce.Do(func() {
		c.errMu.Lock()
		c.err = err
		c.errMu.Unlock()
		c.cancel()
		close(c.done)
	})
}

func (c *Client) readLoop() {
	var loopErr error
	for {
		typ, data, err := c.conn.Read(c.ctx)
		if err != nil {
			loopErr = err
			break
		}
		switch typ {
		case MessageText:
			if len(data) > MaxTextControlBytes {
				_ = c.conn.Close(CloseFrameTooLarge, "control frame too large")
				loopErr = &CloseError{Code: CloseFrameTooLarge, Reason: "control frame too large"}
				break
			}
			if err := ParsePong(data); err != nil {
				_ = c.conn.Close(CloseBadFrame, "bad control frame")
				loopErr = &CloseError{Code: CloseBadFrame, Reason: "bad control frame"}
				break
			}
		case MessageBinary:
			if len(data) > MaxSealedFrameBytes {
				_ = c.conn.Close(CloseFrameTooLarge, "frame too large")
				loopErr = &CloseError{Code: CloseFrameTooLarge, Reason: "frame too large"}
				break
			}
			pt, err := c.opener.Open(data)
			if err != nil {
				code := CloseCryptoFailed
				if errors.Is(err, ErrFrameTooLarge) {
					code = CloseFrameTooLarge
				}
				_ = c.conn.Close(code, "sealed frame rejected")
				loopErr = &CloseError{Code: code, Reason: "sealed frame rejected"}
				break
			}
			resp, err := DecodeResponse(pt)
			if err != nil {
				_ = c.conn.Close(CloseBadFrame, "bad response frame")
				loopErr = &CloseError{Code: CloseBadFrame, Reason: "bad response frame"}
				break
			}
			c.deliver(resp)
		default:
			_ = c.conn.Close(CloseBadFrame, "unexpected frame")
			loopErr = &CloseError{Code: CloseBadFrame, Reason: "unexpected frame"}
		}
		if loopErr != nil {
			break
		}
	}
	c.finish(loopErr)
}

func (c *Client) deliver(resp Response) {
	c.pendingMu.Lock()
	ch := c.pending[resp.ID]
	delete(c.pending, resp.ID)
	c.pendingMu.Unlock()
	if ch != nil {
		ch <- resp
	}
}

func (c *Client) pingLoop() {
	t := time.NewTicker(c.pingInterval)
	defer t.Stop()
	for {
		select {
		case <-c.ctx.Done():
			return
		case <-t.C:
			if err := c.writeText(PingBytes()); err != nil {
				c.finish(err)
				return
			}
		}
	}
}

func (c *Client) writeText(data []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	select {
	case <-c.done:
		return ErrClosed
	default:
	}
	wctx, cancel := context.WithTimeout(c.ctx, 10*time.Second)
	defer cancel()
	return c.conn.Write(wctx, MessageText, data)
}

func (c *Client) sendSealed(ctx context.Context, raw []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	select {
	case <-c.done:
		return ErrClosed
	default:
	}
	frame, err := c.sealer.Seal(raw)
	if err != nil {
		return err
	}
	wctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	if err := c.conn.Write(wctx, MessageBinary, frame); err != nil {
		c.finish(err)
		return err
	}
	return nil
}

// Do sends one sealed request and waits for the correlated response. The
// returned headers are reconstructed as http.Header.
func (c *Client) Do(ctx context.Context, req Request) (int, http.Header, []byte, error) {
	if req.ID == "" {
		req.ID = idgen.UUID()
	}
	raw, err := EncodeRequest(req)
	if err != nil {
		return 0, nil, nil, err
	}
	select {
	case <-c.done:
		return 0, nil, nil, c.Err()
	default:
	}
	ch := make(chan Response, 1)
	c.pendingMu.Lock()
	if _, dup := c.pending[req.ID]; dup {
		c.pendingMu.Unlock()
		return 0, nil, nil, errors.New("channel: duplicate in-flight request id")
	}
	c.pending[req.ID] = ch
	c.pendingMu.Unlock()
	removePending := func() {
		c.pendingMu.Lock()
		delete(c.pending, req.ID)
		c.pendingMu.Unlock()
	}
	if err := c.sendSealed(ctx, raw); err != nil {
		removePending()
		return 0, nil, nil, err
	}
	select {
	case resp := <-ch:
		headers := make(http.Header, len(resp.Headers))
		for k, v := range resp.Headers {
			headers.Set(k, v)
		}
		return resp.Status, headers, resp.Body, nil
	case <-ctx.Done():
		removePending()
		return 0, nil, nil, ctx.Err()
	case <-c.done:
		select {
		case resp := <-ch:
			headers := make(http.Header, len(resp.Headers))
			for k, v := range resp.Headers {
				headers.Set(k, v)
			}
			return resp.Status, headers, resp.Body, nil
		default:
		}
		removePending()
		return 0, nil, nil, c.Err()
	}
}

// Close performs a normal WebSocket close and stops background loops.
func (c *Client) Close() error {
	var err error
	c.closeOnce.Do(func() {
		err = c.conn.Close(1000, "")
		c.finish(ErrClosed)
	})
	return err
}
