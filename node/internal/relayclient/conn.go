package relayclient

import (
	"context"
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/channel"
)

type bridgeMsg struct {
	typ     channel.MessageType
	payload []byte
}

// bridgeConn presents one relay-bridged App connection as a channel.Conn.
type bridgeConn struct {
	id     string
	cc     *controlConn
	in     chan bridgeMsg
	done   chan struct{}
	once   sync.Once
	limit  atomic.Int64
	closed atomic.Bool
	relay  atomic.Bool
}

func newBridgeConn(id string, cc *controlConn) *bridgeConn {
	bc := &bridgeConn{id: id, cc: cc, in: make(chan bridgeMsg, 32), done: make(chan struct{})}
	return bc
}

func (b *bridgeConn) Read(ctx context.Context) (channel.MessageType, []byte, error) {
	select {
	case <-ctx.Done():
		return 0, nil, ctx.Err()
	case <-b.done:
		return 0, nil, b.closeErr()
	case msg := <-b.in:
		return msg.typ, msg.payload, nil
	}
}

func (b *bridgeConn) closeErr() error {
	if b.relay.Load() {
		return &channel.CloseError{Code: int(websocket.StatusNormalClosure), Reason: "relay closed connection"}
	}
	return channel.ErrClosed
}

func (b *bridgeConn) Write(ctx context.Context, typ channel.MessageType, data []byte) error {
	select {
	case <-b.done:
		return channel.ErrClosed
	default:
	}
	var kind byte
	switch typ {
	case channel.MessageText:
		kind = channel.RelayKindText
	case channel.MessageBinary:
		kind = channel.RelayKindBinary
	default:
		return channel.ErrBadFrame
	}
	frame, err := channel.EncodeRelayFrame(b.id, kind, data)
	if err != nil {
		return err
	}
	return b.cc.write(ctx, websocket.MessageBinary, frame, 30*time.Second)
}

// Close notifies the relay and unblocks pending reads.
func (b *bridgeConn) Close(code int, reason string) error {
	b.once.Do(func() {
		b.closed.Store(true)
		close(b.done)
		if b.relay.Load() {
			return
		}
		raw, err := json.Marshal(channel.CloseMessage{
			Type: "close", Conn: b.id, Reason: channel.CloseReason(code, reason),
		})
		if err != nil {
			return
		}
		_ = b.cc.write(context.Background(), websocket.MessageText, raw, 5*time.Second)
	})
	return nil
}

func (b *bridgeConn) SetReadLimit(n int64) { b.limit.Store(n) }

// closeFromRelay stops the local session after the relay closed the App
// connection; no close frame is echoed back.
func (b *bridgeConn) closeFromRelay() {
	b.relay.Store(true)
	b.once.Do(func() {
		b.closed.Store(true)
		close(b.done)
	})
}

func (b *bridgeConn) push(msg bridgeMsg) {
	select {
	case b.in <- msg:
	case <-b.done:
	default:
		// Buffer full: block until drained or closed to preserve frame order.
		select {
		case b.in <- msg:
		case <-b.done:
		}
	}
}

type sessionSet struct {
	mu sync.Mutex
	m  map[string]*bridgeConn
}

func newSessionSet() *sessionSet { return &sessionSet{m: map[string]*bridgeConn{}} }

func (s *sessionSet) add(bc *bridgeConn) {
	s.mu.Lock()
	s.m[bc.id] = bc
	s.mu.Unlock()
}

func (s *sessionSet) remove(id string) *bridgeConn {
	s.mu.Lock()
	bc := s.m[id]
	delete(s.m, id)
	s.mu.Unlock()
	return bc
}

func (s *sessionSet) get(id string) *bridgeConn {
	s.mu.Lock()
	bc := s.m[id]
	s.mu.Unlock()
	return bc
}

func (s *sessionSet) closeAll() {
	s.mu.Lock()
	all := make([]*bridgeConn, 0, len(s.m))
	for id, bc := range s.m {
		delete(s.m, id)
		all = append(all, bc)
	}
	s.mu.Unlock()
	for _, bc := range all {
		bc.closeFromRelay()
	}
}
