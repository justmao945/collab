package channel

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
)

const testNodeID = "11111111-2222-3333-4444-555555555555"

func newTestServer(t *testing.T, srv *Server, handler http.Handler) (wsBase string, ts *httptest.Server) {
	t.Helper()
	if srv.NodeID == "" {
		srv.NodeID = testNodeID
	}
	if srv.NodeName == "" {
		srv.NodeName = "test node"
	}
	if srv.Version == "" {
		srv.Version = "0.1.0"
	}
	if srv.Key == nil {
		srv.Key = testKey(t)
	}
	srv.Handler = handler
	ts = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rest, ok := strings.CutPrefix(r.URL.Path, "/n/")
		if !ok || rest == "" || strings.Contains(rest, "/") || r.Method != http.MethodGet {
			http.NotFound(w, r)
			return
		}
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		ctx := WithHost(context.Background(), r.Host)
		_ = srv.ServeApp(ctx, WrapWebSocket(ws))
	}))
	t.Cleanup(ts.Close)
	return "ws://" + strings.TrimPrefix(ts.URL, "http://"), ts
}

func TestClientHandshakeRequestsAndAuthCloseCodes(t *testing.T) {
	srv := &Server{Host: "node.example:7443"}
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/v1/echo" {
			body, _ := io.ReadAll(r.Body)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"method": r.Method, "uri": r.RequestURI, "host": r.Host,
				"auth": r.Header.Get("Authorization"), "body": string(body),
			})
			return
		}
		w.WriteHeader(200)
		_, _ = w.Write([]byte(`{"ok":true}`))
	})
	wsBase, _ := newTestServer(t, srv, handler)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	client, err := Dial(ctx, wsBase, srv.NodeID, srv.Key, WithPingInterval(20*time.Millisecond))
	if err != nil {
		t.Fatalf("Dial: %v", err)
	}
	defer client.Close()
	if client.NodeName() != "test node" || client.Version() != "0.1.0" {
		t.Fatalf("welcome info = %q %q", client.NodeName(), client.Version())
	}
	status, headers, body, err := client.Do(ctx, Request{
		ID: "req-1", Method: "POST", Path: "/v1/echo?x=1",
		Headers: map[string]string{
			"Authorization": "Bearer abc", "Connection": "keep-alive",
			"Keep-Alive": "timeout=5", "Transfer-Encoding": "chunked",
			"Upgrade": "websocket", "Content-Length": "999", "Host": "evil.example",
		},
		Body: []byte("hello body"),
	})
	if err != nil {
		t.Fatalf("Do: %v", err)
	}
	if status != 200 {
		t.Fatalf("status = %d body=%s", status, body)
	}
	var echoed map[string]any
	if err := json.Unmarshal(body, &echoed); err != nil {
		t.Fatal(err)
	}
	if echoed["method"] != "POST" || echoed["uri"] != "/v1/echo?x=1" || echoed["auth"] != "Bearer abc" ||
		echoed["body"] != "hello body" || echoed["host"] != strings.TrimPrefix(wsBase, "ws://") {
		t.Fatalf("echo = %v", echoed)
	}
	if headers.Get("Content-Type") != "application/json" {
		t.Fatalf("response headers = %v", headers)
	}

	// Give the client ping goroutine a chance to exercise ping/pong.
	time.Sleep(80 * time.Millisecond)
	if status, _, _, err := client.Do(ctx, Request{ID: "req-2", Method: "GET", Path: "/v1/ok"}); err != nil || status != 200 {
		t.Fatalf("request after ping = %d err=%v", status, err)
	}

	// Wrong key fails authentication with 4401.
	wrongKey := testKey(t)
	_, err = Dial(ctx, wsBase, srv.NodeID, wrongKey)
	if ErrorCode(err) != CloseAuthFailed {
		t.Fatalf("wrong key err = %v code=%d", err, ErrorCode(err))
	}
	// Wrong nodeId fails with 4404 on the LAN listener.
	_, err = Dial(ctx, wsBase, "22222222-2222-3333-4444-555555555555", srv.Key)
	if ErrorCode(err) != CloseUnknownNode {
		t.Fatalf("wrong nodeId err = %v code=%d", err, ErrorCode(err))
	}
}

func TestRawHandshakeMalformedAndAuthFailures(t *testing.T) {
	srv := &Server{}
	wsBase, _ := newTestServer(t, srv, http.NotFoundHandler())
	dial := func() *websocket.Conn {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+srv.NodeID, nil)
		if err != nil {
			t.Fatal(err)
		}
		ws.SetReadLimit(MaxSealedFrameBytes + (1 << 20))
		return ws
	}
	readChallenge := func(ws *websocket.Conn) []byte {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		typ, data, err := ws.Read(ctx)
		if err != nil || typ != websocket.MessageText {
			t.Fatalf("challenge read typ=%v err=%v", typ, err)
		}
		_, nonce, err := ParseChallenge(data)
		if err != nil {
			t.Fatal(err)
		}
		return nonce
	}
	writeHello := func(ws *websocket.Conn, nonce, accessKey []byte, nodeID string) {
		cn := bytes.Repeat([]byte{7}, 16)
		sa := bytes.Repeat([]byte{8}, 32)
		mac, _ := HelloMAC(accessKey, nonce, cn)
		raw, _ := MarshalHello(Hello{
			Type: "hello", V: 1, NodeID: nodeID,
			ClientNonce: EncodeB64(cn), SaltA: EncodeB64(sa), MAC: EncodeB64(mac),
		})
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if err := ws.Write(ctx, websocket.MessageText, raw); err != nil {
			t.Fatal(err)
		}
	}

	// Malformed JSON in TEXT → 4400.
	ws := dial()
	_ = readChallenge(ws)
	ctx := context.Background()
	_ = ws.Write(ctx, websocket.MessageText, []byte("{"))
	expectCloseCode(t, ws, CloseBadFrame)

	// Binary before hello → 4400.
	ws = dial()
	_ = readChallenge(ws)
	_ = ws.Write(ctx, websocket.MessageBinary, []byte{1, 2, 3})
	expectCloseCode(t, ws, CloseBadFrame)

	// Unknown control type → 4400.
	ws = dial()
	_ = readChallenge(ws)
	_ = ws.Write(ctx, websocket.MessageText, []byte(`{"type":"bogus"}`))
	expectCloseCode(t, ws, CloseBadFrame)

	// Wrong MAC → 4401.
	ws = dial()
	nonce := readChallenge(ws)
	writeHello(ws, nonce, bytes.Repeat([]byte{9}, 32), srv.NodeID)
	expectCloseCode(t, ws, CloseAuthFailed)

	// Unknown nodeId with valid-looking hello → 4404.
	ws = dial()
	nonce = readChallenge(ws)
	ak, _ := DeriveAccessKey(srv.Key)
	writeHello(ws, nonce, ak, "22222222-2222-3333-4444-555555555555")
	expectCloseCode(t, ws, CloseUnknownNode)
}
