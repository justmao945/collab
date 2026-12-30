package relay_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
	"collab/node/internal/relay"
)

func testSecret(t *testing.T) []byte {
	t.Helper()
	b, err := channel.RandomBytes(32)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func testKey(t *testing.T) []byte {
	t.Helper()
	b, err := channel.RandomBytes(32)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func startRelay(t *testing.T, cfg relay.Config) (string, *relay.Relay) {
	t.Helper()
	if cfg.Secret == nil {
		cfg.Secret = testSecret(t)
	}
	rl, err := relay.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewServer(rl)
	t.Cleanup(func() {
		rl.Close()
		ts.Close()
	})
	return "ws://" + strings.TrimPrefix(ts.URL, "http://"), rl
}

type fakeNode struct {
	t          *testing.T
	ws         *websocket.Conn
	nodeID     string
	key        []byte
	secret     []byte
	server     *channel.Server
	writeMu    sync.Mutex
	mu         sync.Mutex
	sessions   map[string]*fakeBridgeConn
	closed     chan struct{}
	closeOnce  sync.Once
	rejectOpen atomic.Bool
	skipAck    atomic.Bool
}

func startFakeNode(t *testing.T, relayWS string, secret []byte, nodeID string, key []byte, handler http.Handler) *fakeNode {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, relayWS+"/node", nil)
	if err != nil {
		t.Fatalf("fake node dial: %v", err)
	}
	ws.SetReadLimit(int64(channel.MaxBinaryPayloadBytes) + 1024)
	typ, rawCh, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("fake node challenge: typ=%v err=%v", typ, err)
	}
	_, challengeNonce, err := channel.ParseChallenge(rawCh)
	if err != nil {
		t.Fatal(err)
	}
	regKey, err := channel.DeriveRegKey(secret, challengeNonce)
	if err != nil {
		t.Fatal(err)
	}
	nodeNonce, _ := channel.RandomBytes(16)
	accessKey, _ := channel.DeriveAccessKey(key)
	payload, err := channel.MarshalRegisterPayload(nodeID, accessKey)
	if err != nil {
		t.Fatal(err)
	}
	regNonce, _ := channel.RandomBytes(12)
	seal, err := channel.SealRegister(regKey, regNonce, payload)
	if err != nil {
		t.Fatal(err)
	}
	regRaw, _ := json.Marshal(channel.RegisterMessage{
		Type: "register", V: 1, NodeNonce: channel.EncodeB64(nodeNonce), Seal: channel.EncodeB64(seal),
	})
	if err := ws.Write(ctx, websocket.MessageText, regRaw); err != nil {
		t.Fatal(err)
	}
	typ, rawReg, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("fake node registered: typ=%v err=%v", typ, err)
	}
	_, mac, err := channel.ParseRegisteredMessage(rawReg)
	if err != nil || !channel.VerifyMAC(mac, channel.RegisterMAC(secret, nodeNonce)) {
		t.Fatalf("fake node bad registered mac err=%v", err)
	}
	fn := &fakeNode{
		t: t, ws: ws, nodeID: nodeID, key: key, secret: secret,
		sessions: map[string]*fakeBridgeConn{}, closed: make(chan struct{}),
		server: &channel.Server{
			Key: key, NodeID: nodeID, NodeName: "fake node", Version: "0.1.0",
			Handler: handler, IdleTimeout: 10 * time.Second,
		},
	}
	go fn.loop()
	return fn
}

func (fn *fakeNode) markClosed() {
	fn.closeOnce.Do(func() { close(fn.closed); fn.ws.CloseNow() })
	fn.mu.Lock()
	all := make([]*fakeBridgeConn, 0, len(fn.sessions))
	for id, bc := range fn.sessions {
		delete(fn.sessions, id)
		all = append(all, bc)
	}
	fn.mu.Unlock()
	for _, bc := range all {
		bc.closeFromRelay()
	}
}

func (fn *fakeNode) write(typ websocket.MessageType, data []byte) error {
	fn.writeMu.Lock()
	defer fn.writeMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return fn.ws.Write(ctx, typ, data)
}

func (fn *fakeNode) loop() {
	defer fn.markClosed()
	ctx := context.Background()
	for {
		typ, data, err := fn.ws.Read(ctx)
		if err != nil {
			return
		}
		switch typ {
		case websocket.MessageText:
			t, err := channel.ControlType(data)
			if err != nil {
				return
			}
			switch t {
			case "ping":
				_ = fn.write(websocket.MessageText, channel.PongBytes())
			case "open":
				fn.handleOpen(data)
			case "close":
				msg, err := channel.ParseCloseMessage(data)
				if err != nil {
					return
				}
				fn.mu.Lock()
				bc := fn.sessions[msg.Conn]
				delete(fn.sessions, msg.Conn)
				fn.mu.Unlock()
				if bc != nil {
					bc.closeFromRelay()
				}
			case "pong":
			default:
				return
			}
		case websocket.MessageBinary:
			id, kind, payload, err := channel.DecodeRelayFrame(data)
			if err != nil {
				return
			}
			fn.mu.Lock()
			bc := fn.sessions[id]
			fn.mu.Unlock()
			if bc != nil {
				mt := channel.MessageText
				if kind == channel.RelayKindBinary {
					mt = channel.MessageBinary
				}
				bc.push(channel.MessageType(mt), payload)
			}
		}
	}
}

func (fn *fakeNode) handleOpen(data []byte) {
	msg, serverNonce, err := channel.ParseOpenMessage(data)
	if err != nil {
		return
	}
	reject := func(reason string) {
		raw, _ := json.Marshal(channel.CloseMessage{Type: "close", Conn: msg.Conn, Reason: reason})
		_ = fn.write(websocket.MessageText, raw)
	}
	if fn.rejectOpen.Load() {
		reject("auth")
		return
	}
	hello, err := channel.ParseHello(msg.Hello)
	if err != nil {
		reject("auth")
		return
	}
	if err := fn.server.VerifyHello(serverNonce, hello); err != nil {
		reject("auth")
		return
	}
	_, saltA, _, err := channel.HelloFields(hello)
	if err != nil {
		reject("auth")
		return
	}
	sess, welcome, err := fn.server.NewSession(saltA)
	if err != nil {
		reject("4500")
		return
	}
	if fn.skipAck.Load() {
		return
	}
	welcomeRaw, _ := channel.MarshalWelcome(welcome)
	ackRaw, _ := json.Marshal(channel.OpenAckMessage{Type: "open-ack", Conn: msg.Conn, Welcome: json.RawMessage(welcomeRaw)})
	if err := fn.write(websocket.MessageText, ackRaw); err != nil {
		return
	}
	bc := &fakeBridgeConn{fn: fn, id: msg.Conn, in: make(chan fakeInbound, 16), done: make(chan struct{})}
	fn.mu.Lock()
	fn.sessions[msg.Conn] = bc
	fn.mu.Unlock()
	go func() {
		defer func() {
			fn.mu.Lock()
			delete(fn.sessions, msg.Conn)
			fn.mu.Unlock()
		}()
		serr := sess.Serve(context.Background(), bc)
		if bc.relayClosed.Load() || bc.closed.Load() {
			return
		}
		code := channel.ErrorCode(serr)
		if code == 0 {
			code = 1000
		}
		raw, _ := json.Marshal(channel.CloseMessage{Type: "close", Conn: msg.Conn, Reason: channel.CloseReason(code, "")})
		_ = fn.write(websocket.MessageText, raw)
	}()
}

type fakeInbound struct {
	typ     channel.MessageType
	payload []byte
}

type fakeBridgeConn struct {
	fn          *fakeNode
	id          string
	in          chan fakeInbound
	done        chan struct{}
	once        sync.Once
	closed      atomic.Bool
	relayClosed atomic.Bool
}

func (b *fakeBridgeConn) Read(ctx context.Context) (channel.MessageType, []byte, error) {
	select {
	case <-ctx.Done():
		return 0, nil, ctx.Err()
	case <-b.done:
		return 0, nil, &channel.CloseError{Code: 1000, Reason: "closed"}
	case msg := <-b.in:
		return msg.typ, msg.payload, nil
	}
}

func (b *fakeBridgeConn) Write(ctx context.Context, typ channel.MessageType, data []byte) error {
	var kind byte
	if typ == channel.MessageText {
		kind = channel.RelayKindText
	} else {
		kind = channel.RelayKindBinary
	}
	frame, err := channel.EncodeRelayFrame(b.id, kind, data)
	if err != nil {
		return err
	}
	return b.fn.write(websocket.MessageBinary, frame)
}

func (b *fakeBridgeConn) Close(code int, reason string) error {
	b.once.Do(func() {
		b.closed.Store(true)
		close(b.done)
		if b.relayClosed.Load() {
			return
		}
		raw, _ := json.Marshal(channel.CloseMessage{Type: "close", Conn: b.id, Reason: channel.CloseReason(code, reason)})
		_ = b.fn.write(websocket.MessageText, raw)
	})
	return nil
}

func (b *fakeBridgeConn) SetReadLimit(int64) {}

func (b *fakeBridgeConn) closeFromRelay() {
	b.relayClosed.Store(true)
	b.once.Do(func() {
		b.closed.Store(true)
		close(b.done)
	})
}

func (b *fakeBridgeConn) push(typ channel.MessageType, payload []byte) {
	select {
	case b.in <- fakeInbound{typ: typ, payload: payload}:
	case <-b.done:
	}
}

// rawApp completes the sealed App handshake without using channel.Client.
type rawApp struct {
	ws     *websocket.Conn
	sealer *channel.Sealer
	opener *channel.Opener
}

func dialRawApp(t *testing.T, relayWS, nodeID string, key []byte) (*rawApp, []byte, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, relayWS+"/n/"+nodeID, nil)
	if err != nil {
		return nil, nil, err
	}
	ws.SetReadLimit(int64(channel.MaxBinaryPayloadBytes) + 1024)
	typ, rawCh, err := ws.Read(ctx)
	if err != nil {
		return nil, nil, err
	}
	if typ != websocket.MessageText {
		return nil, nil, channel.ErrBadFrame
	}
	_, nonce, err := channel.ParseChallenge(rawCh)
	if err != nil {
		return nil, nil, err
	}
	cn, _ := channel.RandomBytes(16)
	sa, _ := channel.RandomBytes(32)
	ak, _ := channel.DeriveAccessKey(key)
	mac, _ := channel.HelloMAC(ak, nonce, cn)
	rawH, _ := channel.MarshalHello(channel.Hello{
		Type: "hello", V: 1, NodeID: nodeID,
		ClientNonce: channel.EncodeB64(cn), SaltA: channel.EncodeB64(sa), MAC: channel.EncodeB64(mac),
	})
	if err := ws.Write(ctx, websocket.MessageText, rawH); err != nil {
		return nil, nil, err
	}
	typ, rawW, err := ws.Read(ctx)
	if err != nil {
		return nil, nil, err
	}
	if typ != websocket.MessageText {
		return nil, nil, channel.ErrBadFrame
	}
	_, saltN, err := channel.ParseWelcome(rawW)
	if err != nil {
		return nil, nil, err
	}
	connKey, err := channel.DeriveConnKey(key, sa, saltN)
	if err != nil {
		return nil, nil, err
	}
	sealer, _ := channel.NewSealer(connKey, channel.DirAppToNode)
	opener, _ := channel.NewOpener(connKey, channel.DirNodeToApp)
	return &rawApp{ws: ws, sealer: sealer, opener: opener}, rawCh, nil
}

func expectRawClose(t *testing.T, ws *websocket.Conn, want int, timeout time.Duration) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	var lastBytes []byte
	for {
		typ, data, err := ws.Read(ctx)
		if err == nil {
			lastBytes = data
			_ = typ
			continue
		}
		if ctx.Err() != nil {
			t.Fatalf("timed out waiting for close %d (last data %q, err %v)", want, lastBytes, err)
		}
		status := websocket.CloseStatus(err)
		if status == -1 {
			t.Fatalf("read error %v, want close %d", err, want)
		}
		if int(status) != want {
			t.Fatalf("close code = %d, want %d (err %v)", status, want, err)
		}
		return
	}
}
