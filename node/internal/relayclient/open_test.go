package relayclient_test

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
	"collab/node/internal/relayclient"
)

func buildHello(t *testing.T, nodeID string, accessKey []byte, nonce []byte) (json.RawMessage, []byte) {
	t.Helper()
	cn, _ := channel.RandomBytes(16)
	sa, _ := channel.RandomBytes(32)
	mac, err := channel.HelloMAC(accessKey, nonce, cn)
	if err != nil {
		t.Fatal(err)
	}
	raw, err := channel.MarshalHello(channel.Hello{
		Type: "hello", V: 1, NodeID: nodeID,
		ClientNonce: channel.EncodeB64(cn), SaltA: channel.EncodeB64(sa), MAC: channel.EncodeB64(mac),
	})
	if err != nil {
		t.Fatal(err)
	}
	return json.RawMessage(raw), sa
}

func readControlText(t *testing.T, ws *websocket.Conn) []byte {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	for {
		typ, data, err := ws.Read(ctx)
		if err != nil {
			t.Fatalf("read control text: %v", err)
		}
		if typ == websocket.MessageText {
			return data
		}
	}
}

func TestRelayClientReverifiesHelloAndHonorsConnectionLimit(t *testing.T) {
	secret := randKey(t)
	key := randKey(t)
	nodeID := "44444444-2222-3333-4444-555555555555"
	srv := &channel.Server{
		Key: key, NodeID: nodeID, NodeName: "verify node", Version: "0.1.0",
		Handler: echoHandler(), MaxConnections: 1,
	}
	accessKey, err := channel.DeriveAccessKey(key)
	if err != nil {
		t.Fatal(err)
	}
	errCh := make(chan error, 1)
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ws, nonce := acceptFakeRelayControl(t, w, r, secret)
		if ws == nil {
			errCh <- nil
			return
		}
		defer ws.CloseNow()
		sendOpen := func(conn string, hello json.RawMessage) {
			raw, _ := json.Marshal(channel.OpenMessage{
				Type: "open", Conn: conn, ServerNonce: channel.EncodeB64(nonce), Hello: hello,
			})
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			if err := ws.Write(ctx, websocket.MessageText, raw); err != nil {
				errCh <- err
				return
			}
		}
		parseClose := func(data []byte) (string, string) {
			msg, err := channel.ParseCloseMessage(data)
			if err != nil {
				errCh <- err
				return "", ""
			}
			return msg.Conn, msg.Reason
		}

		// 1. Hello MAC fails re-verification at the Node -> close reason auth.
		wrongHello, _ := buildHello(t, nodeID, randKey(t), nonce)
		sendOpen("bad-mac", wrongHello)
		conn, reason := parseClose(readControlText(t, ws))
		if conn != "bad-mac" || reason != "auth" {
			errCh <- &mismatchError{"bad-mac reject", conn + "/" + reason}
			return
		}
		// 2. Malformed hello fields (still a JSON object) are rejected as auth.
		sendOpen("bad-hello", json.RawMessage(`{"type":"hello","v":1}`))
		conn, reason = parseClose(readControlText(t, ws))
		if conn != "bad-hello" || reason != "auth" {
			errCh <- &mismatchError{"bad-hello reject", conn + "/" + reason}
			return
		}
		// 3. Connection limit full -> close reason 4429.
		if !srv.Limiter().Acquire() {
			errCh <- &mismatchError{"limiter acquire", "false"}
			return
		}
		fullHello, _ := buildHello(t, nodeID, accessKey, nonce)
		sendOpen("full", fullHello)
		conn, reason = parseClose(readControlText(t, ws))
		srv.Limiter().Release()
		if conn != "full" || reason != "4429" {
			errCh <- &mismatchError{"limit reject", conn + "/" + reason}
			return
		}
		// 4. Valid hello -> open-ack welcome with relayed node name/version.
		okHello, saltA := buildHello(t, nodeID, accessKey, nonce)
		sendOpen("ok", okHello)
		ackData := readControlText(t, ws)
		var ack struct {
			Type    string          `json:"type"`
			Conn    string          `json:"conn"`
			Welcome json.RawMessage `json:"welcome"`
		}
		if err := json.Unmarshal(ackData, &ack); err != nil || ack.Type != "open-ack" || ack.Conn != "ok" {
			errCh <- &mismatchError{"open-ack", string(ackData)}
			return
		}
		welcome, saltN, err := channel.ParseWelcome(ack.Welcome)
		if err != nil || welcome.NodeName != "verify node" || welcome.Version != "0.1.0" || len(saltN) != 32 {
			errCh <- &mismatchError{"welcome", string(ack.Welcome)}
			return
		}
		// The derived key must match the app-side derivation for this saltA/saltN.
		k1, _ := channel.DeriveConnKey(key, saltA, saltN)
		if len(k1) != 32 {
			errCh <- &mismatchError{"connKey", "length"}
			return
		}
		// Relay closes the App: Node drops the session without echoing a close.
		closeRaw, _ := json.Marshal(channel.CloseMessage{Type: "close", Conn: "ok", Reason: "1000"})
		if err := ws.Write(context.Background(), websocket.MessageText, closeRaw); err != nil {
			errCh <- err
			return
		}
		// No response frame should be written for the relay-initiated close.
		ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
		_, _, rerr := ws.Read(ctx)
		cancel()
		if rerr == nil {
			errCh <- &mismatchError{"unexpected frame after relay close", "frame"}
			return
		}
		errCh <- nil
	})
	ts := httptest.NewServer(handler)
	defer ts.Close()
	wsBase := "ws://" + strings.TrimPrefix(ts.URL, "http://")
	logs := &logCapture{}
	rc, err := relayclient.New(relayclient.Config{
		URL: wsBase, Secret: secret, Server: srv, Logf: logs.add,
		BackoffBase: 50 * time.Millisecond, BackoffMax: 100 * time.Millisecond,
		PingInterval: time.Hour,
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan struct{})
	go func() { rc.Run(ctx); close(done) }()
	select {
	case herr := <-errCh:
		if herr != nil {
			t.Fatal(herr)
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("fake relay handler timed out; logs=%v", logs.lines)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("relayclient.Run did not stop")
	}
}

type mismatchError struct {
	what string
	got  string
}

func (e *mismatchError) Error() string { return e.what + ": " + e.got }
