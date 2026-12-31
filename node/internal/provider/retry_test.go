package provider

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const okSSE = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
	"data: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\n\n" +
	"data: [DONE]\n\n"

type scriptedTransport struct {
	mu      sync.Mutex
	calls   int
	handler func(call int, req *http.Request) (*http.Response, error)
}

func (s *scriptedTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	s.mu.Lock()
	s.calls++
	call := s.calls
	s.mu.Unlock()
	return s.handler(call, req)
}

func resp(status int, body string, header http.Header) *http.Response {
	if header == nil {
		header = http.Header{}
	}
	if header.Get("Content-Type") == "" {
		header.Set("Content-Type", "text/event-stream")
	}
	return &http.Response{StatusCode: status, Header: header, Body: io.NopCloser(strings.NewReader(body))}
}

func withFastRetry(t *testing.T, base time.Duration) {
	t.Helper()
	oldBase, oldJitter, oldCap := retryBaseWait, retryJitterOn, retryTotalCap
	retryBaseWait, retryJitterOn, retryTotalCap = base, false, RetryMaxTotal
	t.Cleanup(func() { retryBaseWait, retryJitterOn, retryTotalCap = oldBase, oldJitter, oldCap })
}

func TestClientRetryMatrix(t *testing.T) {
	withFastRetry(t, time.Millisecond)
	cases := []struct {
		name       string
		failStatus int
		failHeader http.Header
		networkErr bool
		wantClass  string
	}{
		{name: "429 then ok", failStatus: 429, wantClass: ClassRateLimited},
		{name: "429 retry-after zero", failStatus: 429, failHeader: http.Header{"Retry-After": []string{"0"}}, wantClass: ClassRateLimited},
		{name: "503 then ok", failStatus: 503, wantClass: ClassServerError},
		{name: "network then ok", networkErr: true, wantClass: ClassNetwork},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rt := &scriptedTransport{handler: func(call int, req *http.Request) (*http.Response, error) {
				if call == 1 {
					if tc.networkErr {
						return nil, errors.New("dial tcp: connection refused")
					}
					return resp(tc.failStatus, `{"error":{"message":"try later"}}`, tc.failHeader), nil
				}
				return resp(200, okSSE, nil), nil
			}}
			client := New(map[string]string{"opencode-go": "key"}, &http.Client{Transport: rt})
			res, err := client.Stream(context.Background(), baseRequest("opencode-go", "deepseek-v4.1-flash", "high"), nil)
			if err != nil {
				t.Fatalf("stream: %v", err)
			}
			if res.Message.Content != "ok" || res.Retries != 1 || rt.calls != 2 {
				t.Fatalf("result=%+v calls=%d", res, rt.calls)
			}
		})
	}
}

func TestClientRetryExhaustionAndFailureClass(t *testing.T) {
	withFastRetry(t, time.Millisecond)
	for _, tc := range []struct {
		status int
		class  string
	}{
		{429, ClassRateLimited},
		{500, ClassServerError},
		{503, ClassServerError},
	} {
		rt := &scriptedTransport{handler: func(call int, req *http.Request) (*http.Response, error) {
			return resp(tc.status, `{"error":{"message":"down"}}`, nil), nil
		}}
		client := New(map[string]string{"kimi-code": "key"}, &http.Client{Transport: rt})
		_, err := client.Stream(context.Background(), baseRequest("kimi-code", "k3.1-pro", "high"), nil)
		if err == nil || !strings.Contains(err.Error(), tc.class) {
			t.Fatalf("status %d err=%v want class %s", tc.status, err, tc.class)
		}
		if rt.calls != MaxRetryAttempts {
			t.Fatalf("status %d calls=%d want %d", tc.status, rt.calls, MaxRetryAttempts)
		}
		var perr *Error
		if !errors.As(err, &perr) || perr.Class != tc.class || !perr.Exhausted || perr.Retries != MaxRetryAttempts-1 {
			t.Fatalf("error metadata = %+v", perr)
		}
		if !strings.Contains(err.Error(), "["+tc.class+"]") {
			t.Fatalf("bounded error missing class: %v", err)
		}
	}
}

func TestClientRetryAfterIsHonoredAndCapped(t *testing.T) {
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	if got := ParseRetryAfter("7", now); got != 7*time.Second {
		t.Fatalf("seconds = %v", got)
	}
	if got := ParseRetryAfter("999", now); got != RetryMaxAfter {
		t.Fatalf("cap = %v", got)
	}
	if got := ParseRetryAfter(now.Add(5*time.Second).Format(http.TimeFormat), now); got < 4*time.Second || got > 5*time.Second {
		t.Fatalf("date = %v", got)
	}
	if got := ParseRetryAfter("nonsense", now); got != 0 {
		t.Fatalf("invalid = %v", got)
	}
	if d := RetryDelayForError(3, &Error{Status: 429, RetryAfter: 12 * time.Second}); d != 12*time.Second {
		t.Fatalf("explicit retry-after delay = %v", d)
	}
	if d := RetryDelayForError(3, &Error{Status: 429, RetryAfterSet: true}); d != 0 {
		t.Fatalf("zero retry-after delay = %v", d)
	}
}

func TestClientNoRetryAfterOutputOrCheckpoint(t *testing.T) {
	withFastRetry(t, time.Millisecond)
	partialThenError := "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"
	rt := &scriptedTransport{handler: func(call int, req *http.Request) (*http.Response, error) {
		return resp(200, partialThenError, nil), nil
	}}
	client := New(map[string]string{"opencode-go": "key"}, &http.Client{Transport: rt})
	var outputs int
	_, err := client.Stream(context.Background(), baseRequest("opencode-go", "deepseek-v4.1-flash", "high"), func() { outputs++ })
	if err == nil || rt.calls != 1 || outputs != 1 {
		t.Fatalf("after-output err=%v calls=%d outputs=%d", err, rt.calls, outputs)
	}

	rt = &scriptedTransport{handler: func(call int, req *http.Request) (*http.Response, error) {
		return resp(429, `{}`, http.Header{"Retry-After": []string{"0"}}), nil
	}}
	client = New(map[string]string{"opencode-go": "key"}, &http.Client{Transport: rt})
	req := baseRequest("opencode-go", "deepseek-v4.1-flash", "high")
	req.DisableRetry = true
	_, err = client.Stream(context.Background(), req, nil)
	if err == nil || rt.calls != 1 || !strings.Contains(err.Error(), ClassRateLimited) {
		t.Fatalf("checkpoint-disable err=%v calls=%d", err, rt.calls)
	}
}

func TestClientStallBeforeFirstTokenRetries(t *testing.T) {
	withFastRetry(t, time.Millisecond)
	var calls atomic.Int32
	rt := &scriptedTransport{handler: func(call int, req *http.Request) (*http.Response, error) {
		if calls.Add(1) == 1 {
			return &http.Response{StatusCode: 200, Header: http.Header{"Content-Type": []string{"text/event-stream"}},
				Body: io.NopCloser(&blockingReader{ctx: req.Context()})}, nil
		}
		return resp(200, okSSE, nil), nil
	}}
	client := New(map[string]string{"opencode-go": "key"}, &http.Client{Transport: rt})
	client.stall = 20 * time.Millisecond
	res, err := client.Stream(context.Background(), baseRequest("opencode-go", "deepseek-v4.1-flash", "high"), nil)
	if err != nil {
		t.Fatalf("stall retry: %v", err)
	}
	if res.Message.Content != "ok" || res.Retries != 1 || calls.Load() != 2 {
		t.Fatalf("res=%+v calls=%d", res, calls.Load())
	}
}

type blockingReader struct {
	ctx context.Context
	ch  chan struct{}
}

func (b *blockingReader) Read(p []byte) (int, error) {
	if b.ch == nil {
		b.ch = make(chan struct{})
	}
	select {
	case <-b.ctx.Done():
		return 0, b.ctx.Err()
	case <-b.ch:
		return 0, io.EOF
	}
}

func TestProviderPricesAndVisionFlags(t *testing.T) {
	if cost := CostUSD("opencode-go", "deepseek-v4.1-flash", 1_000_000, 1_000_000, 0); cost <= 0 {
		t.Fatalf("known model cost = %v", cost)
	}
	if cost := CostUSD("unknown", "model", 1_000_000, 1_000_000, 0); cost != 0 {
		t.Fatalf("unknown model cost = %v, want 0", cost)
	}
	withCache := CostUSD("kimi-code", "k3.1-pro", 1_000_000, 0, 1_000_000)
	noCache := CostUSD("kimi-code", "k3.1-pro", 1_000_000, 0, 0)
	if !(withCache > 0 && withCache < noCache) {
		t.Fatalf("cache pricing = %v vs %v", withCache, noCache)
	}
	price, ok := LookupPrice("kimi-code", "k3.1-pro")
	if !ok || price.InputPer1M <= 0 || price.OutputPer1M <= 0 {
		t.Fatalf("price lookup = %+v ok=%v", price, ok)
	}
	k31, _ := Lookup("kimi-code", "k3.1-pro")
	ds, _ := Lookup("opencode-go", "deepseek-v4.1-flash")
	flash, _ := Lookup("kimi-code", "k3.2-flash")
	if !k31.Vision || ds.Vision || flash.Vision {
		t.Fatalf("vision flags k3.1=%v deepseek=%v k3.2=%v", k31.Vision, ds.Vision, flash.Vision)
	}
}
