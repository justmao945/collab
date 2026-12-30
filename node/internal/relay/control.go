package relay

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"sync"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
)

type nodeEntry struct {
	id        string
	accessKey []byte
	ctrl      *websocket.Conn
	writeMu   sync.Mutex
	done      chan struct{}
	closeOnce sync.Once

	// apps is guarded by Relay.mu.
	apps map[string]*appConn
}

func (n *nodeEntry) writeFrame(typ websocket.MessageType, data []byte) error {
	select {
	case <-n.done:
		return errors.New("relay: node control closed")
	default:
	}
	n.writeMu.Lock()
	defer n.writeMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return n.ctrl.Write(ctx, typ, data)
}

func (n *nodeEntry) writeText(data []byte) error {
	return n.writeFrame(websocket.MessageText, data)
}

func (n *nodeEntry) writeBinary(data []byte) error {
	return n.writeFrame(websocket.MessageBinary, data)
}

func (n *nodeEntry) close(code int, reason string) {
	n.closeOnce.Do(func() {
		close(n.done)
		closeWSAsync(n.ctrl, code, reason)
	})
}

func (r *Relay) serveControl(w http.ResponseWriter, req *http.Request) {
	if r.isClosed() {
		http.Error(w, "relay closed", http.StatusServiceUnavailable)
		return
	}
	ws, err := acceptWS(w, req)
	if err != nil {
		return
	}
	ws.SetReadLimit(int64(r.cfg.MaxBinaryFrame) + 1024)
	node := &nodeEntry{ctrl: ws, done: make(chan struct{}), apps: map[string]*appConn{}}
	registered := false
	defer func() {
		if !registered {
			node.close(int(websocket.StatusNormalClosure), "")
		}
	}()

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
	typ, data, err := readWS(ws, r.cfg.HandshakeTimeout)
	if err != nil {
		return
	}
	if typ != websocket.MessageText {
		closeWSSync(ws, channel.CloseBadFrame, "expected register")
		return
	}
	if len(data) > r.cfg.MaxTextFrame {
		closeWSSync(ws, channel.CloseFrameTooLarge, "control frame too large")
		return
	}
	if _, nodeNonce, seal, err := channel.ParseRegisterMessage(data); err != nil {
		closeWSSync(ws, channel.CloseBadFrame, "bad register")
		return
	} else if regKey, err := channel.DeriveRegKey(r.cfg.Secret, challengeNonce); err != nil {
		closeWSSync(ws, channel.CloseAuthFailed, "registration failed")
		return
	} else if plaintext, err := channel.OpenRegister(regKey, seal); err != nil {
		closeWSSync(ws, channel.CloseAuthFailed, "registration failed")
		return
	} else if payload, accessKey, err := channel.ParseRegisterPayload(plaintext); err != nil {
		closeWSSync(ws, channel.CloseBadFrame, "bad register payload")
		return
	} else {
		node.id = payload.NodeID
		node.accessKey = accessKey
		if err := r.registerNode(node, ws, nodeNonce); err != nil {
			r.logf("warning", "relay", "node registration rejected")
			return
		}
	}
	registered = true
	r.controlLoop(node, ws)
}

func (r *Relay) registerNode(node *nodeEntry, ws *websocket.Conn, nodeNonce []byte) error {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		closeWSSync(ws, int(websocket.StatusGoingAway), "relay shutdown")
		return errors.New("relay closed")
	}
	old := r.nodes[node.id]
	if old == nil && len(r.nodes) >= r.cfg.MaxNodes {
		r.mu.Unlock()
		closeWSSync(ws, channel.CloseTooManyConnection, "too many nodes")
		return errors.New("too many nodes")
	}
	r.nodes[node.id] = node
	var oldApps []*appConn
	if old != nil {
		for _, a := range old.apps {
			a.nodeInitiated = true
			oldApps = append(oldApps, a)
		}
	}
	r.mu.Unlock()
	if old != nil {
		old.close(channel.CloseNodeReplaced, "node replaced")
		for _, a := range oldApps {
			a.stop(channel.CloseNodeReplaced, "node replaced")
		}
	}
	mac := channel.RegisterMAC(r.cfg.Secret, nodeNonce)
	raw, err := json.Marshal(channel.RegisteredMessage{Type: "registered", V: 1, MAC: channel.EncodeB64(mac)})
	if err != nil {
		r.dropControl(node)
		node.close(channel.CloseBadFrame, "")
		return err
	}
	if err := node.writeText(raw); err != nil {
		r.dropControl(node)
		node.close(int(websocket.StatusNormalClosure), "")
		return err
	}
	r.logf("info", "relay", "node registered")
	return nil
}

func (r *Relay) dropControl(node *nodeEntry) {
	r.mu.Lock()
	if r.nodes[node.id] == node {
		delete(r.nodes, node.id)
	}
	apps := make([]*appConn, 0, len(node.apps))
	for _, a := range node.apps {
		a.nodeInitiated = true
		apps = append(apps, a)
	}
	r.mu.Unlock()
	node.close(channel.CloseNodeOffline, "node offline")
	for _, a := range apps {
		a.stop(channel.CloseNodeOffline, "node offline")
	}
}

func (r *Relay) controlLoop(node *nodeEntry, ws *websocket.Conn) {
	defer r.dropControl(node)
	for {
		typ, data, err := readWS(ws, r.cfg.ControlIdleTimeout)
		if err != nil {
			return
		}
		switch typ {
		case websocket.MessageText:
			if len(data) > r.cfg.MaxTextFrame {
				closeWSSync(ws, channel.CloseFrameTooLarge, "control frame too large")
				return
			}
			if err := r.handleControlText(node, data); err != nil {
				closeWSSync(ws, channel.CloseBadFrame, "bad control frame")
				return
			}
		case websocket.MessageBinary:
			if len(data) > r.cfg.MaxBinaryFrame+1024 {
				closeWSSync(ws, channel.CloseFrameTooLarge, "control frame too large")
				return
			}
			if err := r.handleControlBinary(node, data); err != nil {
				closeWSSync(ws, channel.CloseBadFrame, "bad control frame")
				return
			}
		default:
			closeWSSync(ws, channel.CloseBadFrame, "unexpected frame")
			return
		}
	}
}

func (r *Relay) handleControlText(node *nodeEntry, data []byte) error {
	typ, err := channel.ControlType(data)
	if err != nil {
		return err
	}
	switch typ {
	case "ping":
		if err := channel.ParsePing(data); err != nil {
			return err
		}
		return node.writeText(channel.PongBytes())
	case "pong":
		return channel.ParsePong(data)
	case "open-ack":
		msg, err := channel.ParseOpenAckMessage(data)
		if err != nil {
			return err
		}
		r.mu.Lock()
		app := node.apps[msg.Conn]
		deliver := app != nil && !app.acked
		if deliver {
			app.acked = true
		}
		r.mu.Unlock()
		if deliver {
			select {
			case app.ackCh <- openAck{welcome: append([]byte(nil), msg.Welcome...)}:
			default:
			}
		}
		return nil
	case "close":
		msg, err := channel.ParseCloseMessage(data)
		if err != nil {
			return err
		}
		r.mu.Lock()
		app := node.apps[msg.Conn]
		if app == nil {
			r.mu.Unlock()
			return nil
		}
		if !app.acked {
			app.acked = true
			r.mu.Unlock()
			code, ok := channel.ParseCloseReason(msg.Reason)
			if !ok {
				code = channel.CloseAuthFailed
			}
			select {
			case app.ackCh <- openAck{errCode: code, reason: msg.Reason}:
			default:
			}
			return nil
		}
		app.nodeInitiated = true
		r.mu.Unlock()
		code, ok := channel.ParseCloseReason(msg.Reason)
		if !ok {
			code = int(websocket.StatusNormalClosure)
		}
		app.stop(code, msg.Reason)
		return nil
	default:
		return fmt.Errorf("relay: unknown control type")
	}
}

func (r *Relay) handleControlBinary(node *nodeEntry, data []byte) error {
	connID, kind, payload, err := channel.DecodeRelayFrame(data)
	if err != nil {
		return err
	}
	if len(payload) > r.cfg.MaxBinaryFrame {
		return errors.New("relay: control binary payload too large")
	}
	msgType := websocket.MessageText
	if kind == channel.RelayKindBinary {
		msgType = websocket.MessageBinary
	} else if kind != channel.RelayKindText {
		return errors.New("relay: invalid relay frame kind")
	}
	r.mu.Lock()
	app := node.apps[connID]
	if app == nil || !app.acked {
		r.mu.Unlock()
		return nil
	}
	out := app.out
	done := app.done
	r.mu.Unlock()
	select {
	case out <- relayOut{typ: msgType, payload: payload}:
	case <-done:
	default:
		app.stop(int(websocket.StatusTryAgainLater), "slow app")
	}
	return nil
}
