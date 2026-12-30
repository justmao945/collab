package channel

import (
	"context"
	"errors"
	"sync/atomic"

	"github.com/coder/websocket"
)

// Conn is the minimal WebSocket message transport used by the sealed channel.
// Direct LAN connections wrap *websocket.Conn; relay-bridged connections use
// the same interface over relay control frames.
type Conn interface {
	Read(ctx context.Context) (MessageType, []byte, error)
	Write(ctx context.Context, typ MessageType, data []byte) error
	Close(code int, reason string) error
	SetReadLimit(n int64)
}

type wsConn struct {
	c *websocket.Conn
}

// WrapWebSocket adapts a coder/websocket connection to Conn.
func WrapWebSocket(c *websocket.Conn) Conn { return &wsConn{c: c} }

func (w *wsConn) Read(ctx context.Context) (MessageType, []byte, error) {
	typ, data, err := w.c.Read(ctx)
	if err != nil {
		if status := websocket.CloseStatus(err); status >= 0 {
			var ce websocket.CloseError
			reason := ""
			if errors.As(err, &ce) {
				reason = ce.Reason
			}
			return 0, nil, &CloseError{Code: int(status), Reason: reason}
		}
		return 0, nil, err
	}
	switch typ {
	case websocket.MessageText:
		return MessageText, data, nil
	case websocket.MessageBinary:
		return MessageBinary, data, nil
	default:
		return 0, nil, ErrBadFrame
	}
}

func (w *wsConn) Write(ctx context.Context, typ MessageType, data []byte) error {
	switch typ {
	case MessageText:
		return w.c.Write(ctx, websocket.MessageText, data)
	case MessageBinary:
		return w.c.Write(ctx, websocket.MessageBinary, data)
	default:
		return ErrBadFrame
	}
}

func (w *wsConn) Close(code int, reason string) error {
	return w.c.Close(websocket.StatusCode(code), reason)
}

func (w *wsConn) CloseNow() error { return w.c.CloseNow() }

func (w *wsConn) SetReadLimit(n int64) { w.c.SetReadLimit(n) }

// Limiter bounds concurrent App connections across LAN and relay paths.
type Limiter struct {
	max int32
	cur atomic.Int32
}

// NewLimiter returns a limiter allowing max simultaneous connections. A
// non-positive max defaults to 32.
func NewLimiter(max int) *Limiter {
	if max <= 0 {
		max = 32
	}
	return &Limiter{max: int32(max)}
}

// Acquire reserves one connection slot, reporting false when full.
func (l *Limiter) Acquire() bool {
	for {
		cur := l.cur.Load()
		if cur >= l.max {
			return false
		}
		if l.cur.CompareAndSwap(cur, cur+1) {
			return true
		}
	}
}

// Release frees one reserved slot.
func (l *Limiter) Release() {
	for {
		cur := l.cur.Load()
		if cur <= 0 {
			return
		}
		if l.cur.CompareAndSwap(cur, cur-1) {
			return
		}
	}
}

// Active reports the number of acquired slots.
func (l *Limiter) Active() int { return int(l.cur.Load()) }
