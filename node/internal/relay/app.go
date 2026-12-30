package relay

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"sync"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
)

type relayOut struct {
	typ     websocket.MessageType
	payload []byte
}

type openAck struct {
	welcome []byte
	errCode int
	reason  string
}

type appConn struct {
	id   string
	node *nodeEntry
	ws   *websocket.Conn
	ip   string

	out      chan relayOut
	done     chan struct{}
	stopOnce sync.Once
	ackCh    chan openAck

	// Guarded by Relay.mu.
	acked         bool
	nodeInitiated bool
}

func (a *appConn) stop(code int, reason string) {
	a.stopOnce.Do(func() {
		close(a.done)
		closeWSAsync(a.ws, code, reason)
	})
}

func (r *Relay) serveApp(w http.ResponseWriter, req *http.Request, nodeID string) {
	ws, err := acceptWS(w, req)
	if err != nil {
		return
	}
	ws.SetReadLimit(int64(r.cfg.MaxBinaryFrame) + 1024)
	ip := clientIP(req.RemoteAddr)

	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		closeWSSync(ws, int(websocket.StatusGoingAway), "relay shutdown")
		return
	}
	node := r.nodes[nodeID]
	if node == nil {
		r.mu.Unlock()
		closeWSSync(ws, channel.CloseNodeOffline, "node offline")
		return
	}
	if len(node.apps) >= r.cfg.MaxAppsPerNode || r.ipCounts[ip] >= r.cfg.MaxConnsPerIP {
		r.mu.Unlock()
		closeWSSync(ws, channel.CloseTooManyConnection, "too many connections")
		return
	}
	app := &appConn{
		id: r.newConnID(), node: node, ws: ws, ip: ip,
		out: make(chan relayOut, 16), done: make(chan struct{}), ackCh: make(chan openAck, 1),
	}
	node.apps[app.id] = app
	r.ipCounts[ip]++
	r.mu.Unlock()
	defer r.cleanupApp(app)

	challenge, challengeNonce, err := channel.NewChallenge()
	if err != nil {
		return
	}
	rawChallenge, err := channel.MarshalChallenge(challenge)
	if err != nil {
		return
	}
	if err := writeWS(ws, websocket.MessageText, rawChallenge, r.cfg.HandshakeTimeout); err != nil {
		return
	}
	typ, helloRaw, err := readWS(ws, r.cfg.HandshakeTimeout)
	if err != nil {
		return
	}
	if typ != websocket.MessageText {
		closeWSSync(ws, channel.CloseBadFrame, "expected hello")
		return
	}
	if len(helloRaw) > r.cfg.MaxTextFrame {
		closeWSSync(ws, channel.CloseFrameTooLarge, "control frame too large")
		return
	}
	hello, err := channel.ParseHello(helloRaw)
	if err != nil {
		closeWSSync(ws, channel.CloseBadFrame, "bad hello")
		return
	}
	if hello.NodeID != nodeID {
		closeWSSync(ws, channel.CloseAuthFailed, "authentication failed")
		return
	}
	clientNonce, _, mac, err := channel.HelloFields(hello)
	if err != nil {
		closeWSSync(ws, channel.CloseBadFrame, "bad hello")
		return
	}
	expected, err := channel.HelloMAC(node.accessKey, challengeNonce, clientNonce)
	if err != nil || !channel.VerifyMAC(mac, expected) {
		closeWSSync(ws, channel.CloseAuthFailed, "authentication failed")
		return
	}

	openRaw, err := json.Marshal(channel.OpenMessage{
		Type: "open", Conn: app.id, ServerNonce: channel.EncodeB64(challengeNonce),
		Hello: json.RawMessage(append([]byte(nil), helloRaw...)),
	})
	if err != nil {
		return
	}
	if err := node.writeText(openRaw); err != nil {
		closeWSSync(ws, channel.CloseNodeOffline, "node offline")
		return
	}
	timer := time.NewTimer(r.cfg.OpenAckTimeout)
	defer timer.Stop()
	select {
	case ack := <-app.ackCh:
		if ack.errCode != 0 {
			reason := ack.reason
			if reason == "" {
				reason = "authentication failed"
			}
			closeWSSync(ws, ack.errCode, reason)
			return
		}
		if err := writeWS(ws, websocket.MessageText, ack.welcome, r.cfg.HandshakeTimeout); err != nil {
			return
		}
	case <-timer.C:
		closeWSSync(ws, channel.CloseNodeOffline, "node timeout")
		r.notifyNodeClose(app, "4500")
		return
	case <-app.done:
		return
	}

	go r.appWriteLoop(app)
	for {
		typ, data, err := readWS(ws, r.cfg.AppIdleTimeout)
		if err != nil {
			if errors.Is(err, errIdle) {
				app.stop(int(websocket.StatusNormalClosure), "idle")
				r.notifyNodeClose(app, "idle")
			} else {
				reason := "app-closed"
				if code := channel.ErrorCode(err); code != 0 {
					reason = channel.CloseReason(code, "app-closed")
				}
				r.notifyNodeClose(app, reason)
			}
			return
		}
		var kind byte
		switch typ {
		case websocket.MessageText:
			if len(data) > r.cfg.MaxTextFrame {
				app.stop(channel.CloseFrameTooLarge, "frame too large")
				r.notifyNodeClose(app, "4409")
				return
			}
			kind = channel.RelayKindText
		case websocket.MessageBinary:
			if len(data) > r.cfg.MaxBinaryFrame {
				app.stop(channel.CloseFrameTooLarge, "frame too large")
				r.notifyNodeClose(app, "4409")
				return
			}
			kind = channel.RelayKindBinary
		default:
			return
		}
		frame, err := channel.EncodeRelayFrame(app.id, kind, data)
		if err != nil {
			app.stop(channel.CloseBadFrame, "bad frame")
			r.notifyNodeClose(app, "4400")
			return
		}
		if err := node.writeBinary(frame); err != nil {
			app.stop(channel.CloseNodeOffline, "node offline")
			return
		}
	}
}

func (r *Relay) appWriteLoop(app *appConn) {
	for {
		select {
		case <-app.done:
			return
		case msg := <-app.out:
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			err := app.ws.Write(ctx, msg.typ, msg.payload)
			cancel()
			if err != nil {
				app.stop(int(websocket.StatusNormalClosure), "")
				return
			}
		}
	}
}

func (r *Relay) cleanupApp(app *appConn) {
	r.mu.Lock()
	if cur, ok := app.node.apps[app.id]; ok && cur == app {
		delete(app.node.apps, app.id)
		r.decIPLocked(app.ip)
	}
	r.mu.Unlock()
	app.stop(int(websocket.StatusNormalClosure), "")
}

func (r *Relay) notifyNodeClose(app *appConn, reason string) {
	r.mu.Lock()
	initiated := app.nodeInitiated
	r.mu.Unlock()
	if initiated {
		return
	}
	raw, err := json.Marshal(channel.CloseMessage{Type: "close", Conn: app.id, Reason: reason})
	if err != nil {
		return
	}
	_ = app.node.writeText(raw)
}
