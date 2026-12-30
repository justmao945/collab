package relay_test

import (
	"context"
	"encoding/json"
	"fmt"
	"testing"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
	"collab/node/internal/relay"
)

func rawRegisterControl(t *testing.T, wsBase string, secret []byte, nodeID string, key []byte) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/node", nil)
	if err != nil {
		t.Fatal(err)
	}
	ws.SetReadLimit(int64(channel.MaxBinaryPayloadBytes) + 1024)
	typ, rawCh, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("challenge typ=%v err=%v", typ, err)
	}
	_, nonce, err := channel.ParseChallenge(rawCh)
	if err != nil {
		t.Fatal(err)
	}
	regKey, _ := channel.DeriveRegKey(secret, nonce)
	accessKey, _ := channel.DeriveAccessKey(key)
	payload, _ := channel.MarshalRegisterPayload(nodeID, accessKey)
	regNonce, _ := channel.RandomBytes(12)
	seal, _ := channel.SealRegister(regKey, regNonce, payload)
	nodeNonce, _ := channel.RandomBytes(16)
	raw, _ := json.Marshal(channel.RegisterMessage{
		Type: "register", V: 1, NodeNonce: channel.EncodeB64(nodeNonce), Seal: channel.EncodeB64(seal),
	})
	if err := ws.Write(ctx, websocket.MessageText, raw); err != nil {
		t.Fatal(err)
	}
	typ, rawReg, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("registered typ=%v err=%v", typ, err)
	}
	_, mac, err := channel.ParseRegisteredMessage(rawReg)
	if err != nil || !channel.VerifyMAC(mac, channel.RegisterMAC(secret, nodeNonce)) {
		t.Fatalf("registered mac err=%v", err)
	}
	return ws
}

func dialRawWS(t *testing.T, wsBase, nodeID string) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
	if err != nil {
		t.Fatalf("raw app dial: %v", err)
	}
	return ws
}

func holdRawApp(t *testing.T, wsBase, nodeID string) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	ws, _, err := websocket.Dial(ctx, wsBase+"/n/"+nodeID, nil)
	if err != nil {
		t.Fatalf("hold app dial: %v", err)
	}
	// Reading the challenge ensures the relay registered this App before the
	// next connection is attempted.
	typ, data, err := ws.Read(ctx)
	if err != nil || typ != websocket.MessageText {
		t.Fatalf("hold app challenge: typ=%v err=%v", typ, err)
	}
	if _, _, err := channel.ParseChallenge(data); err != nil {
		t.Fatalf("hold app challenge parse: %v", err)
	}
	return ws
}

func expectImmediateClose(t *testing.T, ws *websocket.Conn, want int) {
	t.Helper()
	// Give the relay a moment to send the close frame.
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	typ, data, err := ws.Read(ctx)
	if err == nil {
		t.Fatalf("got frame typ=%v data=%q before close %d", typ, data, want)
	}
	status := websocket.CloseStatus(err)
	if int(status) != want {
		t.Fatalf("close code = %d (%v), want %d", status, err, want)
	}
}

func TestRelayPerNodeAndPerIPAppLimits(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret})
	nodeA := "aaaaaaaa-2222-3333-4444-555555555555"
	startFakeNode(t, wsBase, secret, nodeA, testKey(t), echoHandler())
	var held []*websocket.Conn
	t.Cleanup(func() {
		for _, ws := range held {
			_ = ws.CloseNow()
		}
	})
	for range relay.DefaultMaxAppsPerNode {
		held = append(held, holdRawApp(t, wsBase, nodeA))
	}
	over := dialRawWS(t, wsBase, nodeA)
	expectImmediateClose(t, over, channel.CloseTooManyConnection)
	_ = over.CloseNow()

	// Per-IP limit: 32 active App connections from 127.0.0.1 across nodes;
	// the 33rd is rejected even for a fresh node with no Apps.
	wsBase2, _ := startRelay(t, relay.Config{Secret: secret})
	for i := range 4 {
		nodeID := fmt.Sprintf("bbbbbbbb-0000-0000-0000-00000000000%d", i)
		startFakeNode(t, wsBase2, secret, nodeID, testKey(t), echoHandler())
		for range relay.DefaultMaxAppsPerNode {
			held = append(held, holdRawApp(t, wsBase2, nodeID))
		}
	}
	freshNode := "cccccccc-0000-0000-0000-000000000000"
	startFakeNode(t, wsBase2, secret, freshNode, testKey(t), echoHandler())
	overIP := dialRawWS(t, wsBase2, freshNode)
	expectImmediateClose(t, overIP, channel.CloseTooManyConnection)
	_ = overIP.CloseNow()
}

func TestRelayNodeRegistrationLimitAndMalformedControl(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret, MaxNodes: 2})
	ws1 := rawRegisterControl(t, wsBase, secret, "dddddddd-0000-0000-0000-000000000001", testKey(t))
	defer ws1.CloseNow()
	ws2 := rawRegisterControl(t, wsBase, secret, "dddddddd-0000-0000-0000-000000000002", testKey(t))
	defer ws2.CloseNow()
	// Third registration is rejected with 4429.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ws3, _, err := websocket.Dial(ctx, wsBase+"/node", nil)
	if err != nil {
		t.Fatal(err)
	}
	_, rawCh, err := ws3.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	_, nonce, _ := channel.ParseChallenge(rawCh)
	regKey, _ := channel.DeriveRegKey(secret, nonce)
	accessKey, _ := channel.DeriveAccessKey(testKey(t))
	payload, _ := channel.MarshalRegisterPayload("dddddddd-0000-0000-0000-000000000003", accessKey)
	regNonce, _ := channel.RandomBytes(12)
	seal, _ := channel.SealRegister(regKey, regNonce, payload)
	nodeNonce, _ := channel.RandomBytes(16)
	rawReg, _ := json.Marshal(channel.RegisterMessage{
		Type: "register", V: 1, NodeNonce: channel.EncodeB64(nodeNonce), Seal: channel.EncodeB64(seal),
	})
	_ = ws3.Write(ctx, websocket.MessageText, rawReg)
	expectImmediateClose(t, ws3, channel.CloseTooManyConnection)
	_ = ws3.CloseNow()

	// Malformed control frame closes the control socket with 4400.
	_ = ws1.Write(ctx, websocket.MessageText, []byte("{"))
	expectRawClose(t, ws1, channel.CloseBadFrame, 2*time.Second)
	// Malformed relay binary frame also closes control with 4400.
	_ = ws2.Write(ctx, websocket.MessageBinary, []byte{0xC0, 1, 'a', 1})
	expectRawClose(t, ws2, channel.CloseBadFrame, 2*time.Second)
}

func TestRelayFrameLimits(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret})
	nodeID := "eeeeeeee-2222-3333-4444-555555555555"
	key := testKey(t)
	startFakeNode(t, wsBase, secret, nodeID, key, echoHandler())

	// TEXT over 64 KiB -> 4409.
	app, _, err := dialRawApp(t, wsBase, nodeID, key)
	if err != nil {
		t.Fatalf("raw app dial: %v", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := app.ws.Write(ctx, websocket.MessageText, make([]byte, channel.MaxTextControlBytes+1)); err != nil {
		t.Fatal(err)
	}
	expectRawClose(t, app.ws, channel.CloseFrameTooLarge, 3*time.Second)
	_ = app.ws.CloseNow()

	// BINARY over 8 MiB + 64 -> 4409.
	app2, _, err := dialRawApp(t, wsBase, nodeID, key)
	if err != nil {
		t.Fatalf("raw app dial 2: %v", err)
	}
	if err := app2.ws.Write(ctx, websocket.MessageBinary, make([]byte, relay.DefaultMaxBinaryFrame+1)); err != nil {
		t.Fatal(err)
	}
	expectRawClose(t, app2.ws, channel.CloseFrameTooLarge, 5*time.Second)
	_ = app2.ws.CloseNow()
}

func TestRelayAppIdleAndOpenAckTimeout(t *testing.T) {
	secret := testSecret(t)
	wsBase, _ := startRelay(t, relay.Config{Secret: secret, AppIdleTimeout: 150 * time.Millisecond})
	nodeID := "ffffffff-2222-3333-4444-555555555555"
	key := testKey(t)
	startFakeNode(t, wsBase, secret, nodeID, key, echoHandler())
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	client, err := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(0))
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-client.Done():
	case <-time.After(3 * time.Second):
		t.Fatal("idle app connection was not closed by relay")
	}
	_ = client.Close()

	// Open-ack timeout closes the App with 4500.
	wsBase2, _ := startRelay(t, relay.Config{Secret: secret, OpenAckTimeout: 120 * time.Millisecond})
	fn := startFakeNode(t, wsBase2, secret, nodeID, key, echoHandler())
	fn.skipAck.Store(true)
	_, err = channel.Dial(ctx, wsBase2, nodeID, key)
	if channel.ErrorCode(err) != channel.CloseNodeOffline {
		t.Fatalf("open-ack timeout err = %v code=%d, want 4500", err, channel.ErrorCode(err))
	}
	fn.skipAck.Store(false)
	client2, err := channel.Dial(ctx, wsBase2, nodeID, key, channel.WithPingInterval(0))
	if err != nil {
		t.Fatalf("dial after open-ack timeout: %v", err)
	}
	_ = client2.Close()
}
