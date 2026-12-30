package relay_test

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"testing"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
	"collab/node/internal/relay"
)

func echoHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "text/plain")
		w.Header().Set("X-Echo-Method", r.Method)
		w.WriteHeader(200)
		_, _ = w.Write(append([]byte(r.URL.Path+":"), body...))
	})
}

func TestRelayHealthAndRouting(t *testing.T) {
	wsBase, _ := startRelay(t, relay.Config{})
	resp, err := http.Get("http://" + wsBase[len("ws://"):] + "/healthz")
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("healthz status=%v err=%v", resp, err)
	}
	_ = resp.Body.Close()
	for _, tc := range []struct {
		method, path string
	}{
		{"POST", "/healthz"}, {"GET", "/unknown"}, {"GET", "/n/"}, {"GET", "/n/a/b"}, {"POST", "/n/node"},
	} {
		req, _ := http.NewRequest(tc.method, "http://"+wsBase[len("ws://"):]+tc.path, nil)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != 404 && resp.StatusCode != 405 {
			t.Fatalf("%s %s status=%d, want 404", tc.method, tc.path, resp.StatusCode)
		}
	}
}

func TestRelayRegistrationBridgeAndAuth(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret})
	key := testKey(t)
	nodeID := "11111111-2222-3333-4444-555555555555"
	fn := startFakeNode(t, wsBase, secret, nodeID, key, echoHandler())

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	client, err := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(20*time.Millisecond))
	if err != nil {
		t.Fatalf("Dial through relay: %v", err)
	}
	defer client.Close()
	if client.NodeName() != "fake node" || client.Version() != "0.1.0" {
		t.Fatalf("welcome = %q %q", client.NodeName(), client.Version())
	}
	status, headers, body, err := client.Do(ctx, channel.Request{
		Method: "POST", Path: "/v1/echo?x=1", Body: []byte("hello relay"),
	})
	if err != nil || status != 200 || string(body) != "/v1/echo:hello relay" || headers.Get("X-Echo-Method") != "POST" {
		t.Fatalf("first Do = %d %q %v err=%v", status, body, headers, err)
	}
	// Let the client send at least one TEXT ping through the relay; the fake
	// node echoes pong verbatim.
	time.Sleep(90 * time.Millisecond)
	status, _, body, err = client.Do(ctx, channel.Request{Method: "GET", Path: "/v1/ping"})
	if err != nil || status != 200 || string(body) != "/v1/ping:" {
		t.Fatalf("Do after ping = %d %q err=%v", status, body, err)
	}

	// Wrong key: relay rejects hello with 4401.
	if _, err := channel.Dial(ctx, wsBase, nodeID, testKey(t)); channel.ErrorCode(err) != channel.CloseAuthFailed {
		t.Fatalf("wrong key err = %v code=%d", err, channel.ErrorCode(err))
	}

	// Unknown nodeId: close 4500 before any challenge.
	ws, _, err := websocket.Dial(ctx, wsBase+"/n/22222222-2222-3333-4444-555555555555", nil)
	if err != nil {
		t.Fatal(err)
	}
	rctx, rcancel := context.WithTimeout(context.Background(), 2*time.Second)
	typ, data, rerr := ws.Read(rctx)
	rcancel()
	if rerr == nil {
		t.Fatalf("unknown node got frame typ=%v data=%q, want close 4500", typ, data)
	}
	if status := websocket.CloseStatus(rerr); int(status) != channel.CloseNodeOffline {
		t.Fatalf("unknown node close = %d (%v), want 4500", status, rerr)
	}
	_ = ws.CloseNow()

	// Hello nodeId mismatch: relay rejects with 4401.
	ws2, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
	if err != nil {
		t.Fatal(err)
	}
	typ, rawCh, err := ws2.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("challenge read typ=%v err=%v", typ, err)
	}
	_, nonce, err := channel.ParseChallenge(rawCh)
	if err != nil {
		t.Fatal(err)
	}
	cn, _ := channel.RandomBytes(16)
	sa, _ := channel.RandomBytes(32)
	ak, _ := channel.DeriveAccessKey(key)
	mac, _ := channel.HelloMAC(ak, nonce, cn)
	rawH, _ := channel.MarshalHello(channel.Hello{
		Type: "hello", V: 1, NodeID: "33333333-3333-3333-3333-333333333333",
		ClientNonce: channel.EncodeB64(cn), SaltA: channel.EncodeB64(sa), MAC: channel.EncodeB64(mac),
	})
	if err := ws2.Write(ctx, websocket.MessageText, rawH); err != nil {
		t.Fatal(err)
	}
	expectRawClose(t, ws2, channel.CloseAuthFailed, 2*time.Second)
	_ = ws2.CloseNow()

	// Node rejects the open with reason "auth" -> relay closes App 4401.
	fn.rejectOpen.Store(true)
	if _, err := channel.Dial(ctx, wsBase, nodeID, key); channel.ErrorCode(err) != channel.CloseAuthFailed {
		t.Fatalf("open rejection err = %v code=%d", err, channel.ErrorCode(err))
	}
	fn.rejectOpen.Store(false)
	// The rejected App must not leak a per-node slot.
	client2, err := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(0))
	if err != nil {
		t.Fatalf("dial after open rejection: %v", err)
	}
	_ = client2.Close()
}

func TestRelayRegistrationAuthFailure(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/node", nil)
	if err != nil {
		t.Fatal(err)
	}
	typ, rawCh, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("challenge typ=%v err=%v", typ, err)
	}
	_, nonce, err := channel.ParseChallenge(rawCh)
	if err != nil {
		t.Fatal(err)
	}
	// Encrypt registration with the wrong relay secret.
	wrongSecret := testSecret(t)
	regKey, _ := channel.DeriveRegKey(wrongSecret, nonce)
	accessKey, _ := channel.DeriveAccessKey(testKey(t))
	payload, _ := channel.MarshalRegisterPayload("44444444-4444-4444-4444-444444444444", accessKey)
	regNonce, _ := channel.RandomBytes(12)
	seal, _ := channel.SealRegister(regKey, regNonce, payload)
	nodeNonce, _ := channel.RandomBytes(16)
	raw, _ := json.Marshal(channel.RegisterMessage{
		Type: "register", V: 1, NodeNonce: channel.EncodeB64(nodeNonce), Seal: channel.EncodeB64(seal),
	})
	if err := ws.Write(ctx, websocket.MessageText, raw); err != nil {
		t.Fatal(err)
	}
	expectRawClose(t, ws, channel.CloseAuthFailed, 2*time.Second)
}

func TestRelayNodeReplacementAndOffline(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret})
	nodeID := "55555555-5555-5555-5555-555555555555"
	key1 := testKey(t)
	key2 := testKey(t)
	fn1 := startFakeNode(t, wsBase, secret, nodeID, key1, echoHandler())
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	client1, err := channel.Dial(ctx, wsBase, nodeID, key1, channel.WithPingInterval(0))
	if err != nil {
		t.Fatal(err)
	}
	defer client1.Close()
	if status, _, _, err := client1.Do(ctx, channel.Request{Method: "GET", Path: "/one"}); err != nil || status != 200 {
		t.Fatalf("client1 Do = %d err=%v", status, err)
	}

	// Registering the same nodeId replaces the old control socket and closes
	// its App connections with 4501.
	fn2 := startFakeNode(t, wsBase, secret, nodeID, key2, echoHandler())
	select {
	case <-fn1.closed:
	case <-time.After(3 * time.Second):
		t.Fatal("old control socket was not closed on replacement")
	}
	select {
	case <-client1.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("old App connection was not closed on node replacement")
	}
	if code := channel.ErrorCode(client1.Err()); code != channel.CloseNodeReplaced {
		t.Fatalf("old app close code = %d err=%v, want 4501", code, client1.Err())
	}
	client2, err := channel.Dial(ctx, wsBase, nodeID, key2, channel.WithPingInterval(0))
	if err != nil {
		t.Fatalf("new key dial: %v", err)
	}
	defer client2.Close()
	if status, _, _, err := client2.Do(ctx, channel.Request{Method: "GET", Path: "/two"}); err != nil || status != 200 {
		t.Fatalf("client2 Do = %d err=%v", status, err)
	}

	// Node going offline closes active Apps with 4500 and rejects new ones
	// before challenge.
	_ = fn2.ws.CloseNow()
	select {
	case <-client2.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("app not closed when node went offline")
	}
	if code := channel.ErrorCode(client2.Err()); code != channel.CloseNodeOffline {
		t.Fatalf("offline app close code = %d err=%v, want 4500", code, client2.Err())
	}
	deadline := time.Now().Add(2 * time.Second)
	for {
		ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
		if err != nil {
			t.Fatal(err)
		}
		rctx, rcancel := context.WithTimeout(context.Background(), 2*time.Second)
		_, _, rerr := ws.Read(rctx)
		rcancel()
		if rerr != nil && int(websocket.CloseStatus(rerr)) == channel.CloseNodeOffline {
			_ = ws.CloseNow()
			break
		}
		_ = ws.CloseNow()
		if time.Now().After(deadline) {
			t.Fatalf("node still registered after control close: %v", rerr)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func TestRelayControlIdleTimeoutClosesControl(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret, ControlIdleTimeout: 120 * time.Millisecond})
	nodeID := "66666666-6666-6666-6666-666666666666"
	key := testKey(t)
	fn := startFakeNode(t, wsBase, secret, nodeID, key, echoHandler())
	select {
	case <-fn.closed:
	case <-time.After(3 * time.Second):
		t.Fatal("idle control socket was not closed")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
	if err != nil {
		t.Fatal(err)
	}
	_, _, rerr := ws.Read(ctx)
	if rerr == nil || int(websocket.CloseStatus(rerr)) != channel.CloseNodeOffline {
		t.Fatalf("app after idle control drop: err=%v status=%v", rerr, websocket.CloseStatus(rerr))
	}
	_ = ws.CloseNow()
}
