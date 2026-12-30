package omprpc

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sync"
)

const (
	maxQueuedFrames     = 100000
	maxQueuedEventBytes = 64 << 20
)

type responseResult struct {
	resp Response
	err  error
}

// Client speaks the omp JSONL RPC protocol over a command pipe pair. A
// background reader decodes frames, routes responses by id, and queues events
// for NextFrame callers.
type Client struct {
	w       io.Writer
	dec     *decoder
	writeMu sync.Mutex

	mu         sync.Mutex
	nextID     int
	pending    map[string]chan responseResult
	events     []Frame
	eventLen   int
	ready      *Ready
	readyCh    chan struct{}
	doneCh     chan struct{}
	doneOnce   sync.Once
	readErr    error
	closed     bool
	overflow   bool
	negotiated int

	notify chan struct{}
}

// New starts reading protocol frames from r. Writes go to w.
func New(w io.Writer, r io.Reader) *Client {
	c := &Client{
		w:       w,
		dec:     newDecoder(r),
		pending: map[string]chan responseResult{},
		readyCh: make(chan struct{}),
		doneCh:  make(chan struct{}),
		notify:  make(chan struct{}, 1),
	}
	go c.readLoop()
	return c
}

func (c *Client) readLoop() {
	for {
		raw, err := c.dec.readLogical()
		if err != nil {
			c.fail(err)
			return
		}
		kind, err := frameType(raw)
		if err != nil {
			c.fail(err)
			return
		}
		switch kind {
		case "ready":
			ready, err := decodeReady(raw)
			if err != nil {
				c.fail(err)
				return
			}
			c.mu.Lock()
			if c.ready == nil {
				c.ready = &ready
				if ready.MaxReassembledFrameBytes > 0 && ready.MaxReassembledFrameBytes <= MaxReassembledFrameBytes {
					c.dec.setReassembledLimit(ready.MaxReassembledFrameBytes)
				}
			}
			c.mu.Unlock()
			select {
			case <-c.readyCh:
			default:
				close(c.readyCh)
			}
		case "response":
			resp, err := decodeResponse(raw)
			if err != nil {
				c.fail(err)
				return
			}
			c.mu.Lock()
			ch := c.pending[resp.ID]
			if ch != nil && resp.ID != "" {
				delete(c.pending, resp.ID)
			}
			c.mu.Unlock()
			if ch != nil && resp.ID != "" {
				ch <- responseResult{resp: resp}
			}
		default:
			c.pushEvent(Frame{Type: kind, Raw: append(json.RawMessage(nil), raw...)})
		}
	}
}

func (c *Client) fail(err error) {
	if err == nil {
		err = io.EOF
	}
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return
	}
	c.closed = true
	if c.readErr == nil {
		c.readErr = err
	}
	pending := c.pending
	c.pending = map[string]chan responseResult{}
	c.mu.Unlock()
	for _, ch := range pending {
		ch <- responseResult{err: c.readErr}
	}
	c.doneOnce.Do(func() { close(c.doneCh) })
}

func (c *Client) pushEvent(frame Frame) {
	c.mu.Lock()
	if c.closed || c.overflow {
		c.mu.Unlock()
		return
	}
	if len(c.events) >= maxQueuedFrames || c.eventLen+len(frame.Raw) > maxQueuedEventBytes {
		c.overflow = true
		c.mu.Unlock()
		c.fail(errors.New("omp rpc: event queue limit exceeded"))
		return
	}
	c.events = append(c.events, frame)
	c.eventLen += len(frame.Raw)
	c.mu.Unlock()
	select {
	case c.notify <- struct{}{}:
	default:
	}
}

func (c *Client) terminalErrorLocked() error {
	if c.readErr != nil {
		return c.readErr
	}
	return io.EOF
}

// WaitReady waits for the startup ready frame or a terminal reader error.
func (c *Client) WaitReady(ctx context.Context) (Ready, error) {
	for {
		c.mu.Lock()
		if c.ready != nil {
			ready := *c.ready
			c.mu.Unlock()
			return ready, nil
		}
		if c.closed {
			err := c.terminalErrorLocked()
			c.mu.Unlock()
			return Ready{}, err
		}
		c.mu.Unlock()
		select {
		case <-c.readyCh:
		case <-c.doneCh:
		case <-ctx.Done():
			return Ready{}, ctx.Err()
		}
	}
}

// Negotiate performs the protocol v2 handshake advertised in the ready frame.
func (c *Client) Negotiate(ctx context.Context) error {
	c.mu.Lock()
	ready := c.ready
	c.mu.Unlock()
	if ready == nil {
		return errors.New("omp rpc: ready frame not received")
	}
	supported := false
	for _, v := range ready.SupportedProtocolVersions {
		if v == 2 {
			supported = true
			break
		}
	}
	if !supported {
		return errors.New("omp rpc: runtime does not support protocol v2")
	}
	resp, err := c.Request(ctx, "negotiate_protocol", map[string]any{"protocolVersion": 2})
	if err != nil {
		return err
	}
	if !resp.Success {
		return fmt.Errorf("omp rpc: negotiate_protocol failed: %s", resp.ErrorText())
	}
	var data struct {
		ProtocolVersion int `json:"protocolVersion"`
	}
	if err := json.Unmarshal(resp.Data, &data); err != nil || data.ProtocolVersion != 2 {
		return errors.New("omp rpc: negotiate_protocol returned an unexpected protocol version")
	}
	c.mu.Lock()
	c.negotiated = 2
	c.mu.Unlock()
	return nil
}

func (c *Client) nextRequestID() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.nextID++
	return fmt.Sprintf("req-%d", c.nextID)
}

// Request sends one command with a generated correlated id and waits for its
// response.
func (c *Client) Request(ctx context.Context, command string, fields map[string]any) (Response, error) {
	return c.RequestWithID(ctx, c.nextRequestID(), command, fields)
}

// RequestWithID sends one command with a caller-chosen id. Prompt ids chosen
// here are later matched against their prompt_result frames.
func (c *Client) RequestWithID(ctx context.Context, id, command string, fields map[string]any) (Response, error) {
	if id == "" {
		return Response{}, errors.New("omp rpc: request id is required")
	}
	payload := make(map[string]any, len(fields)+2)
	for k, v := range fields {
		payload[k] = v
	}
	payload["id"] = id
	payload["type"] = command
	ch := make(chan responseResult, 1)
	c.mu.Lock()
	if c.closed {
		err := c.terminalErrorLocked()
		c.mu.Unlock()
		return Response{}, err
	}
	c.pending[id] = ch
	c.mu.Unlock()
	if err := c.writeJSON(payload); err != nil {
		c.removePending(id)
		return Response{}, err
	}
	select {
	case res := <-ch:
		return res.resp, res.err
	case <-ctx.Done():
		c.removePending(id)
		return Response{}, ctx.Err()
	case <-c.doneCh:
		select {
		case res := <-ch:
			return res.resp, res.err
		default:
		}
		c.removePending(id)
		c.mu.Lock()
		err := c.terminalErrorLocked()
		c.mu.Unlock()
		return Response{}, err
	}
}

func (c *Client) removePending(id string) {
	c.mu.Lock()
	delete(c.pending, id)
	c.mu.Unlock()
}

// Send writes one uncorrelated inbound frame such as extension_ui_response.
func (c *Client) Send(v any) error {
	return c.writeJSON(v)
}

func (c *Client) writeJSON(v any) error {
	raw, err := json.Marshal(v)
	if err != nil {
		return err
	}
	raw = append(raw, '\n')
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	c.mu.Lock()
	closed := c.closed
	c.mu.Unlock()
	if closed {
		return io.ErrClosedPipe
	}
	n, err := c.w.Write(raw)
	if err != nil {
		return err
	}
	if n != len(raw) {
		return io.ErrShortWrite
	}
	return nil
}

// NextFrame returns the next queued protocol event.
func (c *Client) NextFrame(ctx context.Context) (Frame, error) {
	for {
		c.mu.Lock()
		if len(c.events) > 0 {
			frame := c.events[0]
			c.events = c.events[1:]
			c.eventLen -= len(frame.Raw)
			c.mu.Unlock()
			return frame, nil
		}
		if c.closed {
			err := c.terminalErrorLocked()
			c.mu.Unlock()
			return Frame{}, err
		}
		c.mu.Unlock()
		select {
		case <-c.notify:
		case <-c.doneCh:
		case <-ctx.Done():
			return Frame{}, ctx.Err()
		}
	}
}
