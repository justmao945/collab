package omprpc

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"testing"
	"time"
)

type testHarness struct {
	t        *testing.T
	client   *Client
	toOmp    *bufio.Reader
	toOmpW   *io.PipeWriter
	fromOmp  *io.PipeWriter
	cleanups []func()
}

func newTestHarness(t *testing.T) *testHarness {
	t.Helper()
	toOmpR, toOmpW := io.Pipe()
	fromOmpR, fromOmpW := io.Pipe()
	c := New(toOmpW, fromOmpR)
	h := &testHarness{t: t, client: c, toOmp: bufio.NewReader(toOmpR), toOmpW: toOmpW, fromOmp: fromOmpW}
	h.cleanups = append(h.cleanups, func() {
		_ = toOmpW.Close()
		_ = toOmpR.Close()
		_ = fromOmpW.Close()
		_ = fromOmpR.Close()
	})
	t.Cleanup(func() {
		for _, fn := range h.cleanups {
			fn()
		}
	})
	return h
}

func (h *testHarness) writeRaw(raw string) {
	h.t.Helper()
	if _, err := io.WriteString(h.fromOmp, raw); err != nil {
		h.t.Fatalf("write server frame: %v", err)
	}
}

func (h *testHarness) writeJSON(v any) {
	h.t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		h.t.Fatal(err)
	}
	h.writeRaw(string(raw) + "\n")
}

func (h *testHarness) readRequest() map[string]any {
	h.t.Helper()
	line, err := h.toOmp.ReadString('\n')
	if err != nil {
		h.t.Fatalf("read client request: %v", err)
	}
	var req map[string]any
	if err := json.Unmarshal([]byte(line), &req); err != nil {
		h.t.Fatalf("client request %q: %v", line, err)
	}
	return req
}

func (h *testHarness) nextFrame(ctx context.Context) (Frame, error) {
	type result struct {
		frame Frame
		err   error
	}
	ch := make(chan result, 1)
	go func() {
		f, err := h.client.NextFrame(ctx)
		ch <- result{f, err}
	}()
	select {
	case res := <-ch:
		return res.frame, res.err
	case <-ctx.Done():
		h.t.Fatal("NextFrame timed out")
		return Frame{}, ctx.Err()
	}
}

func TestReadyAndNegotiateProtocolV2(t *testing.T) {
	h := newTestHarness(t)
	h.writeJSON(map[string]any{
		"type": "ready", "protocolVersion": 1, "supportedProtocolVersions": []int{1, 2},
		"maxFrameBytes": 1048576, "maxReassembledFrameBytes": 67108864,
		"supportsBashExcludeFromContext": true,
	})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	ready, err := h.client.WaitReady(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if ready.ProtocolVersion != 1 || len(ready.SupportedProtocolVersions) != 2 || ready.MaxReassembledFrameBytes != 64<<20 || !ready.SupportsBashExcludeFromContext {
		t.Fatalf("ready = %+v", ready)
	}
	negErr := make(chan error, 1)
	go func() { negErr <- h.client.Negotiate(ctx) }()
	req := h.readRequest()
	if req["type"] != "negotiate_protocol" || req["protocolVersion"] != float64(2) || req["id"] == "" {
		t.Fatalf("negotiate request = %v", req)
	}
	h.writeJSON(map[string]any{
		"id": req["id"], "type": "response", "command": "negotiate_protocol",
		"success": true, "data": map[string]any{"protocolVersion": 2},
	})
	if err := <-negErr; err != nil {
		t.Fatalf("Negotiate: %v", err)
	}
}

func TestResponseCorrelationByIDOutOfOrder(t *testing.T) {
	h := newTestHarness(t)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	type res struct {
		resp Response
		err  error
	}
	ch1 := make(chan res, 1)
	ch2 := make(chan res, 1)
	go func() {
		r, err := h.client.Request(ctx, "get_state", nil)
		ch1 <- res{r, err}
	}()
	go func() {
		r, err := h.client.Request(ctx, "get_last_assistant_text", nil)
		ch2 <- res{r, err}
	}()
	reqA := h.readRequest()
	reqB := h.readRequest()
	if reqA["id"] == reqB["id"] {
		t.Fatalf("duplicate request ids: %v %v", reqA, reqB)
	}
	stateReq, textReq := reqA, reqB
	if reqA["type"] == "get_last_assistant_text" {
		stateReq, textReq = reqB, reqA
	}
	// Respond in reverse order of arrival.
	h.writeJSON(map[string]any{
		"id": textReq["id"], "type": "response", "command": "get_last_assistant_text",
		"success": true, "data": map[string]any{"text": "second"},
	})
	h.writeJSON(map[string]any{
		"id": stateReq["id"], "type": "response", "command": "get_state",
		"success": true, "data": map[string]any{"sessionId": "s1"},
	})
	r1 := <-ch1
	r2 := <-ch2
	var stateRes, textRes res
	if r1.resp.Command == "get_state" {
		stateRes, textRes = r1, r2
	} else {
		stateRes, textRes = r2, r1
	}
	if stateRes.err != nil || stateRes.resp.Command != "get_state" || !strings.Contains(string(stateRes.resp.Data), "s1") {
		t.Fatalf("state response = %+v err=%v", stateRes.resp, stateRes.err)
	}
	if textRes.err != nil || textRes.resp.Command != "get_last_assistant_text" || !strings.Contains(string(textRes.resp.Data), "second") {
		t.Fatalf("text response = %+v err=%v", textRes.resp, textRes.err)
	}
}

func TestReassembleRPCChunkFrames(t *testing.T) {
	h := newTestHarness(t)
	payload := `{"type":"message_end","message":{"role":"assistant","content":"` + strings.Repeat("x", 4000) + `"}}` + "\n"
	full := strings.TrimSuffix(payload, "\n")
	partA := full[:1500]
	partB := full[1500:3000]
	partC := full[3000:]
	chunks := []string{partA, partB, partC}
	for i, part := range chunks {
		h.writeJSON(map[string]any{
			"type": "rpc_chunk", "chunkId": "rpc-1", "index": i, "count": len(chunks),
			"byteLength": len(full), "data": base64.StdEncoding.EncodeToString([]byte(part)),
		})
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	frame, err := h.nextFrame(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if frame.Type != "message_end" || string(frame.Raw) != full {
		t.Fatalf("frame type=%q len=%d want len=%d", frame.Type, len(frame.Raw), len(full))
	}
}

func TestMalformedFramesFailClient(t *testing.T) {
	validChunk := func(id string, index, count, byteLength int, data []byte) map[string]any {
		return map[string]any{
			"type": "rpc_chunk", "chunkId": id, "index": index, "count": count,
			"byteLength": byteLength, "data": base64.StdEncoding.EncodeToString(data),
		}
	}
	valid := []byte(`{"type":"notice","level":"info","message":"hello"}`)
	cases := []struct {
		name  string
		write func(h *testHarness)
		want  string
	}{
		{"invalid json", func(h *testHarness) { h.writeRaw("{not json\n") }, "malformed frame"},
		{"missing type", func(h *testHarness) { h.writeRaw(`{"id":"x"}` + "\n") }, "missing type"},
		{"not object", func(h *testHarness) { h.writeRaw("[1,2,3]\n") }, "JSON object"},
		{"chunk missing fields", func(h *testHarness) {
			h.writeJSON(map[string]any{"type": "rpc_chunk", "chunkId": "c", "index": 0})
		}, "missing required fields"},
		{"chunk bad start index", func(h *testHarness) {
			h.writeJSON(validChunk("c", 1, 2, len(valid), valid))
		}, "must start at index 0"},
		{"chunk bad index/count", func(h *testHarness) {
			h.writeJSON(validChunk("c", 0, 0, len(valid), valid))
		}, "invalid index/count"},
		{"chunk oversized declared", func(h *testHarness) {
			h.writeJSON(validChunk("c", 0, 1, MaxReassembledFrameBytes+1, valid))
		}, "exceeds"},
		{"chunk invalid base64", func(h *testHarness) {
			h.writeJSON(map[string]any{
				"type": "rpc_chunk", "chunkId": "c", "index": 0, "count": 1,
				"byteLength": 3, "data": "!!!not-base64!!!",
			})
		}, "base64"},
		{"chunk interleaved ids", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 2, len(valid), valid[:5]))
			h.writeJSON(validChunk("b", 1, 2, len(valid), valid[5:]))
		}, "interleaved"},
		{"chunk out of order", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 3, len(valid), valid[:5]))
			h.writeJSON(validChunk("a", 2, 3, len(valid), valid[10:]))
		}, "out of order"},
		{"chunk interrupted by frame", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 2, len(valid), valid[:5]))
			h.writeJSON(map[string]any{"type": "notice", "message": "oops"})
		}, "interrupted"},
		{"chunk length mismatch", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 1, len(valid)+5, valid))
		}, "declared"},
		{"chunk data exceeds byteLength", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 1, len(valid)-1, valid))
		}, "exceeds declared byteLength"},
		{"reassembled invalid utf8", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 1, 1, []byte{0xff}))
		}, "UTF-8"},
		{"reassembled not json", func(h *testHarness) {
			h.writeJSON(validChunk("a", 0, 1, 4, []byte("nope")))
		}, "JSON object"},
		{"response malformed", func(h *testHarness) {
			// A valid JSON object whose response fields have the wrong shape
			// fails when decoded as a response.
			h.writeRaw(`{"type":"response","id":"r1","success":"yes"}` + "\n")
		}, "malformed response"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			h := newTestHarness(t)
			tc.write(h)
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			_, err := h.nextFrame(ctx)
			if err == nil {
				t.Fatal("expected error, got nil")
			}
			if !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error = %v, want contains %q", err, tc.want)
			}
		})
	}
}

func TestPhysicalFrameLimit(t *testing.T) {
	h := newTestHarness(t)
	go func() {
		line := `{"type":"notice","message":"` + strings.Repeat("a", MaxPhysicalFrameBytes+10) + `"}` + "\n"
		_, _ = io.WriteString(h.fromOmp, line)
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_, err := h.nextFrame(ctx)
	if err == nil || !strings.Contains(err.Error(), "physical frame exceeds") {
		t.Fatalf("error = %v, want physical frame limit error", err)
	}
}

func TestUnmatchedAndCancelledRequests(t *testing.T) {
	h := newTestHarness(t)
	ctx, cancel := context.WithCancel(context.Background())
	reqErr := make(chan error, 1)
	go func() {
		_, err := h.client.Request(ctx, "get_state", nil)
		reqErr <- err
	}()
	_ = h.readRequest()
	cancel()
	if err := <-reqErr; !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled request error = %v", err)
	}
	// A late response for the cancelled request is ignored.
	h.writeJSON(map[string]any{"id": "req-1", "type": "response", "command": "get_state", "success": true})
	// The client still serves later frames.
	h.writeJSON(map[string]any{"type": "notice", "level": "info", "message": "still alive"})
	ctx2, cancel2 := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel2()
	frame, err := h.nextFrame(ctx2)
	if err != nil || frame.Type != "notice" {
		t.Fatalf("frame after late response = %+v err=%v", frame, err)
	}
}
