package channel

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
)

func expectCloseCode(t *testing.T, ws *websocket.Conn, want int) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	for {
		_, _, err := ws.Read(ctx)
		if err == nil {
			continue
		}
		status := websocket.CloseStatus(err)
		if status == -1 {
			t.Fatalf("read error %v, want close code %d", err, want)
		}
		if int(status) != want {
			t.Fatalf("close code = %d (%v), want %d", status, err, want)
		}
		return
	}
}

type rawPeer struct {
	ws     *websocket.Conn
	key    []byte
	sealer *Sealer
	opener *Opener
	nodeID string
}

func dialRawPeer(t *testing.T, wsBase, nodeID string, key []byte) *rawPeer {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
	if err != nil {
		t.Fatal(err)
	}
	ws.SetReadLimit(MaxSealedFrameBytes + (1 << 20))
	_, rawCh, err := ws.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, nonce, err := ParseChallenge(rawCh)
	if err != nil {
		t.Fatal(err)
	}
	cn := bytes.Repeat([]byte{3}, 16)
	sa := bytes.Repeat([]byte{4}, 32)
	ak, _ := DeriveAccessKey(key)
	mac, _ := HelloMAC(ak, nonce, cn)
	rawH, _ := MarshalHello(Hello{
		Type: "hello", V: 1, NodeID: nodeID,
		ClientNonce: EncodeB64(cn), SaltA: EncodeB64(sa), MAC: EncodeB64(mac),
	})
	if err := ws.Write(ctx, websocket.MessageText, rawH); err != nil {
		t.Fatal(err)
	}
	_, rawW, err := ws.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, saltN, err := ParseWelcome(rawW)
	if err != nil {
		t.Fatal(err)
	}
	connKey, err := DeriveConnKey(key, sa, saltN)
	if err != nil {
		t.Fatal(err)
	}
	sealer, _ := NewSealer(connKey, DirAppToNode)
	opener, _ := NewOpener(connKey, DirNodeToApp)
	return &rawPeer{ws: ws, key: connKey, sealer: sealer, opener: opener, nodeID: nodeID}
}

func (p *rawPeer) sendSealed(t *testing.T, req Request) []byte {
	t.Helper()
	raw, err := EncodeRequest(req)
	if err != nil {
		t.Fatal(err)
	}
	frame, err := p.sealer.Seal(raw)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if err := p.ws.Write(ctx, websocket.MessageBinary, frame); err != nil {
		t.Fatal(err)
	}
	return frame
}

func (p *rawPeer) readResponse(t *testing.T) Response {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	typ, data, err := p.ws.Read(ctx)
	if err != nil {
		t.Fatalf("read response: %v", err)
	}
	if typ != websocket.MessageBinary {
		t.Fatalf("response type = %v", typ)
	}
	pt, err := p.opener.Open(data)
	if err != nil {
		t.Fatalf("open response: %v", err)
	}
	resp, err := DecodeResponse(pt)
	if err != nil {
		t.Fatalf("decode response: %v", err)
	}
	return resp
}

func TestServerReplayTamperBadVersionAndOversize(t *testing.T) {
	srv := &Server{}
	wsBase, _ := newTestServer(t, srv, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	ctx := context.Background()

	// Replayed exact frame → 4410 after first response.
	p := dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	frame := p.sendSealed(t, Request{ID: "r1", Method: "GET", Path: "/x"})
	resp := p.readResponse(t)
	if resp.Status != 200 || string(resp.Body) != "ok" {
		t.Fatalf("first response = %+v", resp)
	}
	if err := p.ws.Write(ctx, websocket.MessageBinary, frame); err != nil {
		t.Fatal(err)
	}
	expectCloseCode(t, p.ws, CloseCryptoFailed)

	// Tampered ciphertext → 4410.
	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	raw, _ := EncodeRequest(Request{ID: "r2", Method: "GET", Path: "/x"})
	frame, _ = p.sealer.Seal(raw)
	frame[len(frame)-1] ^= 0x01
	_ = p.ws.Write(ctx, websocket.MessageBinary, frame)
	expectCloseCode(t, p.ws, CloseCryptoFailed)

	// Wrong version → 4410.
	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	raw, _ = EncodeRequest(Request{ID: "r3", Method: "GET", Path: "/x"})
	frame, _ = p.sealer.Seal(raw)
	frame[0] = 2
	_ = p.ws.Write(ctx, websocket.MessageBinary, frame)
	expectCloseCode(t, p.ws, CloseCryptoFailed)

	// Oversized binary frame (>8 MiB) → 4409.
	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	_ = p.ws.Write(ctx, websocket.MessageBinary, make([]byte, MaxSealedFrameBytes+1))
	expectCloseCode(t, p.ws, CloseFrameTooLarge)

	// Malformed and unknown TEXT frames → 4400.
	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	_ = p.ws.Write(ctx, websocket.MessageText, []byte("{"))
	expectCloseCode(t, p.ws, CloseBadFrame)

	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	_ = p.ws.Write(ctx, websocket.MessageText, []byte(`{"type":"hello"}`))
	expectCloseCode(t, p.ws, CloseBadFrame)

	// Ping → pong.
	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	_ = p.ws.Write(ctx, websocket.MessageText, PingBytes())
	rctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	typ, data, err := p.ws.Read(rctx)
	if err != nil || typ != websocket.MessageText || string(data) != `{"type":"pong"}` {
		t.Fatalf("pong typ=%v data=%s err=%v", typ, data, err)
	}
}

func TestServerDuplicateInFlightIDAndBodyTooLarge(t *testing.T) {
	release := make(chan struct{})
	srv := &Server{MaxResponseBytes: 128}
	wsBase, _ := newTestServer(t, srv, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/block" {
			<-release
			_, _ = w.Write([]byte("done"))
			return
		}
		_, _ = w.Write(bytes.Repeat([]byte("x"), 512))
	}))
	p := dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	p.sendSealed(t, Request{ID: "same", Method: "GET", Path: "/block"})
	p.sendSealed(t, Request{ID: "same", Method: "GET", Path: "/block"})
	expectCloseCode(t, p.ws, CloseBadFrame)
	close(release)

	p = dialRawPeer(t, wsBase, srv.NodeID, srv.Key)
	p.sendSealed(t, Request{ID: "big", Method: "GET", Path: "/big"})
	resp := p.readResponse(t)
	if resp.Status != http.StatusInternalServerError || !bytes.Contains(resp.Body, []byte("exceeds size limit")) {
		t.Fatalf("oversized handler response = %d %s", resp.Status, resp.Body)
	}
}

func TestConcurrentRequestCorrelationAndHopHeaders(t *testing.T) {
	srv := &Server{Host: "node.example:7443"}
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		for _, h := range []string{"Connection", "Keep-Alive", "Transfer-Encoding", "Upgrade", "Content-Length", "Host"} {
			if r.Header.Get(h) != "" {
				t.Errorf("request hop-by-hop/Host header %s was not dropped", h)
			}
		}
		body, _ := io.ReadAll(r.Body)
		delay := 0
		if r.URL.Query().Get("delay") == "slow" {
			delay = 60
		}
		time.Sleep(time.Duration(delay) * time.Millisecond)
		w.Header().Set("Connection", "close")
		w.Header().Set("Keep-Alive", "timeout=1")
		w.Header().Set("X-Result", r.URL.Query().Get("n"))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(200)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"n": r.URL.Query().Get("n"), "body": string(body), "host": r.Host,
		})
	})
	wsBase, _ := newTestServer(t, srv, handler)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	client, err := Dial(ctx, wsBase, srv.NodeID, srv.Key, WithPingInterval(0))
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	var wg sync.WaitGroup
	errs := make(chan error, 12)
	for i := range 12 {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			path := fmt.Sprintf("/v1/test?n=%d", i)
			if i%2 == 0 {
				path += "&delay=slow"
			}
			status, headers, body, err := client.Do(ctx, Request{
				ID: fmt.Sprintf("req-%d", i), Method: "POST", Path: path,
				Headers: map[string]string{"Connection": "x"}, Body: []byte(fmt.Sprintf("body-%d", i)),
			})
			if err != nil {
				errs <- fmt.Errorf("req %d: %w", i, err)
				return
			}
			var out map[string]any
			if err := json.Unmarshal(body, &out); err != nil {
				errs <- err
				return
			}
			if status != 200 || out["n"] != fmt.Sprintf("%d", i) || out["body"] != fmt.Sprintf("body-%d", i) ||
				out["host"] != strings.TrimPrefix(wsBase, "ws://") || headers.Get("X-Result") != fmt.Sprintf("%d", i) ||
				headers.Get("Connection") != "" || headers.Get("Keep-Alive") != "" {
				errs <- fmt.Errorf("req %d mismatch status=%d out=%v headers=%v", i, status, out, headers)
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}
}

func TestServerConnectionLimitAndIdleTimeout(t *testing.T) {
	// Connection limit: MaxConnections=2, third connection gets 4429.
	srv := &Server{MaxConnections: 2}
	wsBase, _ := newTestServer(t, srv, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var held []*websocket.Conn
	for range 2 {
		ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+srv.NodeID, nil)
		if err != nil {
			t.Fatal(err)
		}
		// Keep connection open inside the handler after reading challenge.
		if _, _, err := ws.Read(ctx); err != nil {
			t.Fatal(err)
		}
		held = append(held, ws)
	}
	_, err := Dial(ctx, wsBase, srv.NodeID, srv.Key)
	if ErrorCode(err) != CloseTooManyConnection {
		t.Fatalf("third connection err = %v code=%d", err, ErrorCode(err))
	}
	for _, ws := range held {
		_ = ws.Close(1000, "")
	}
	// Wait for permits to drain, then confirm a new connection works.
	deadline := time.Now().Add(2 * time.Second)
	for srv.Limiter().Active() != 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	client, err := Dial(ctx, wsBase, srv.NodeID, srv.Key, WithPingInterval(0))
	if err != nil {
		t.Fatalf("dial after release: %v", err)
	}
	_ = client.Close()

	// Idle timeout closes a silent connection and releases its slot.
	srv2 := &Server{IdleTimeout: 80 * time.Millisecond}
	wsBase2, _ := newTestServer(t, srv2, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	c2, err := Dial(ctx, wsBase2, srv2.NodeID, srv2.Key, WithPingInterval(0))
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	select {
	case <-c2.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("idle connection was not closed by server")
	}
	deadline = time.Now().Add(2 * time.Second)
	for srv2.Limiter().Active() != 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if srv2.Limiter().Active() != 0 {
		t.Fatalf("idle connection leaked limiter slot: %d", srv2.Limiter().Active())
	}
}
