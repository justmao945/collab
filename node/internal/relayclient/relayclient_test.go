package relayclient_test

import (
	"context"
	"encoding/json"
	"io"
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
	"collab/node/internal/relayclient"
)

func randKey(t *testing.T) []byte {
	t.Helper()
	b, err := channel.RandomBytes(32)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

type logCapture struct {
	mu    sync.Mutex
	lines []string
}

func (l *logCapture) add(level, source, message string) {
	l.mu.Lock()
	l.lines = append(l.lines, message)
	l.mu.Unlock()
}

func (l *logCapture) count(sub string) int {
	l.mu.Lock()
	defer l.mu.Unlock()
	n := 0
	for _, line := range l.lines {
		if strings.Contains(line, sub) {
			n++
		}
	}
	return n
}

func waitFor(t *testing.T, timeout time.Duration, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func echoHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "text/plain")
		w.WriteHeader(200)
		_, _ = w.Write(append([]byte(r.URL.Path+":"), body...))
	})
}

func TestRelayClientBridgesAppThroughInProcessRelay(t *testing.T) {
	secret := randKey(t)
	key := randKey(t)
	nodeID := "11111111-2222-3333-4444-555555555555"
	srv := &channel.Server{
		Key: key, NodeID: nodeID, NodeName: "relay node", Version: "0.1.0",
		Handler: echoHandler(),
	}
	rl, err := relay.New(relay.Config{Secret: secret})
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewServer(rl)
	t.Cleanup(func() {
		rl.Close()
		ts.Close()
	})
	wsBase := "ws://" + strings.TrimPrefix(ts.URL, "http://")
	logs := &logCapture{}
	rc, err := relayclient.New(relayclient.Config{
		URL: wsBase, Secret: secret, Server: srv, Logf: logs.add,
		BackoffBase: 20 * time.Millisecond, BackoffMax: 100 * time.Millisecond,
		PingInterval: 30 * time.Millisecond,
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	runDone := make(chan struct{})
	go func() {
		rc.Run(ctx)
		close(runDone)
	}()
	t.Cleanup(func() { <-runDone })

	var client *channel.Client
	waitFor(t, 4*time.Second, "channel dial through relay", func() bool {
		c, derr := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(0))
		if derr != nil {
			return false
		}
		client = c
		return true
	})
	defer client.Close()
	if client.NodeName() != "relay node" || client.Version() != "0.1.0" {
		t.Fatalf("welcome = %q %q", client.NodeName(), client.Version())
	}
	status, _, body, err := client.Do(ctx, channel.Request{Method: "POST", Path: "/v1/echo", Body: []byte("via relay")})
	if err != nil || status != 200 || string(body) != "/v1/echo:via relay" {
		t.Fatalf("Do = %d %q err=%v", status, body, err)
	}
	// Exercise Node->relay ping/pong keepalive and a second request.
	time.Sleep(120 * time.Millisecond)
	status, _, body, err = client.Do(ctx, channel.Request{Method: "GET", Path: "/v1/second"})
	if err != nil || status != 200 || string(body) != "/v1/second:" {
		t.Fatalf("second Do = %d %q err=%v", status, body, err)
	}
	if logs.count("relay connected") != 1 {
		t.Fatalf("relay connected logs = %v", logs.lines)
	}
	cancel()
	<-runDone
	// Cancel closes all bridged App connections.
	select {
	case <-client.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("bridged client not closed after relayclient shutdown")
	}
}

func acceptFakeRelayControl(t *testing.T, w http.ResponseWriter, r *http.Request, secret []byte) (*websocket.Conn, []byte) {
	t.Helper()
	ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
	if err != nil {
		return nil, nil
	}
	ws.SetReadLimit(int64(channel.MaxBinaryPayloadBytes) + 1024)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	ch, nonce, err := channel.NewChallenge()
	if err != nil {
		return nil, nil
	}
	rawCh, _ := channel.MarshalChallenge(ch)
	if err := ws.Write(ctx, websocket.MessageText, rawCh); err != nil {
		return nil, nil
	}
	typ, rawReg, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		return nil, nil
	}
	_, nodeNonce, seal, err := channel.ParseRegisterMessage(rawReg)
	if err != nil {
		return nil, nil
	}
	regKey, err := channel.DeriveRegKey(secret, nonce)
	if err != nil {
		return nil, nil
	}
	pt, err := channel.OpenRegister(regKey, seal)
	if err != nil {
		return nil, nil
	}
	if _, _, err := channel.ParseRegisterPayload(pt); err != nil {
		return nil, nil
	}
	mac := channel.RegisterMAC(secret, nodeNonce)
	rawRegAck, _ := json.Marshal(channel.RegisteredMessage{Type: "registered", V: 1, MAC: channel.EncodeB64(mac)})
	if err := ws.Write(ctx, websocket.MessageText, rawRegAck); err != nil {
		return nil, nil
	}
	return ws, nonce
}

func TestRelayClientReconnectsAndLogsStateChanges(t *testing.T) {
	secret := randKey(t)
	key := randKey(t)
	nodeID := "22222222-2222-3333-4444-555555555555"
	srv := &channel.Server{Key: key, NodeID: nodeID, NodeName: "n", Version: "0.1.0", Handler: echoHandler()}
	var attempts atomic.Int32
	secondLive := make(chan struct{})
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, nonce := acceptFakeRelayControl(t, w, r, secret)
		if ws == nil {
			return
		}
		n := attempts.Add(1)
		ctx := context.Background()
		if n == 1 {
			// Force a disconnect right after successful registration.
			go func() {
				time.Sleep(30 * time.Millisecond)
				_ = ws.CloseNow()
			}()
			_, _, _ = ws.Read(ctx)
			return
		}
		// Second connection: stay alive and reply pong to Node pings.
		for {
			typ, data, err := ws.Read(ctx)
			if err != nil {
				return
			}
			if typ == websocket.MessageText {
				if t, _ := channel.ControlType(data); t == "ping" {
					_ = ws.Write(ctx, websocket.MessageText, channel.PongBytes())
				}
			}
			select {
			case <-secondLive:
			default:
				close(secondLive)
			}
			_ = nonce
		}
	})
	ts := httptest.NewServer(handler)
	defer ts.Close()
	wsBase := "ws://" + strings.TrimPrefix(ts.URL, "http://")
	logs := &logCapture{}
	rc, err := relayclient.New(relayclient.Config{
		URL: wsBase, Secret: secret, Server: srv, Logf: logs.add,
		BackoffBase: 20 * time.Millisecond, BackoffMax: 80 * time.Millisecond,
		PingInterval: 25 * time.Millisecond, ControlIdleTimeout: time.Second,
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() { rc.Run(ctx); close(done) }()
	select {
	case <-secondLive:
	case <-time.After(4 * time.Second):
		t.Fatalf("client did not reconnect: attempts=%d logs=%v", attempts.Load(), logs.lines)
	}
	if logs.count("relay connected") < 2 {
		t.Fatalf("expected connected log on each registration: %v", logs.lines)
	}
	if logs.count("relay disconnected") != 1 {
		t.Fatalf("expected one disconnected state change: %v", logs.lines)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("relayclient.Run did not stop")
	}
}

func TestRelayClientAuthFailureLogsAndRetries(t *testing.T) {
	secret := randKey(t)
	key := randKey(t)
	nodeID := "33333333-2222-3333-4444-555555555555"
	srv := &channel.Server{Key: key, NodeID: nodeID, NodeName: "n", Version: "0.1.0", Handler: echoHandler()}
	var attempts atomic.Int32
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		ch, _, _ := channel.NewChallenge()
		rawCh, _ := channel.MarshalChallenge(ch)
		_ = ws.Write(ctx, websocket.MessageText, rawCh)
		_, rawReg, rerr := ws.Read(ctx)
		if rerr != nil {
			return
		}
		_, _, _, err = channel.ParseRegisterMessage(rawReg)
		if err != nil {
			return
		}
		attempts.Add(1)
		// Wrong registered MAC.
		bad := make([]byte, 32)
		rawAck, _ := json.Marshal(channel.RegisteredMessage{Type: "registered", V: 1, MAC: channel.EncodeB64(bad)})
		_ = ws.Write(ctx, websocket.MessageText, rawAck)
		_, _, _ = ws.Read(ctx)
		_ = ws.CloseNow()
	})
	ts := httptest.NewServer(handler)
	defer ts.Close()
	wsBase := "ws://" + strings.TrimPrefix(ts.URL, "http://")
	logs := &logCapture{}
	rc, err := relayclient.New(relayclient.Config{
		URL: wsBase, Secret: secret, Server: srv, Logf: logs.add,
		BackoffBase: 15 * time.Millisecond, BackoffMax: 40 * time.Millisecond,
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() { rc.Run(ctx); close(done) }()
	waitFor(t, 3*time.Second, "relay authentication failed log", func() bool {
		return logs.count("relay authentication failed") >= 1
	})
	waitFor(t, 3*time.Second, "retry after auth failure", func() bool {
		return attempts.Load() >= 2
	})
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("relayclient.Run did not stop")
	}
	// State change logged once; auth failure logged with the exact required text.
	if logs.count("relay unavailable") > 1 {
		t.Fatalf("unavailable state logged more than once: %v", logs.lines)
	}
}
