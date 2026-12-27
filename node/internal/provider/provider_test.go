package provider

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"
)

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

type recordingTransport struct {
	mu       sync.Mutex
	requests []recordedRequest
	body     string
	status   int
}

type recordedRequest struct {
	URL     string
	Headers http.Header
	Body    map[string]any
}

func (r *recordingTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	raw, _ := io.ReadAll(req.Body)
	var body map[string]any
	_ = json.Unmarshal(raw, &body)
	r.mu.Lock()
	r.requests = append(r.requests, recordedRequest{URL: req.URL.String(), Headers: req.Header.Clone(), Body: body})
	r.mu.Unlock()
	status := r.status
	if status == 0 {
		status = 200
	}
	return &http.Response{
		StatusCode: status,
		Header:     http.Header{"Content-Type": []string{"text/event-stream"}},
		Body:       io.NopCloser(strings.NewReader(r.body)),
		Request:    req,
	}, nil
}

func baseRequest(providerID, modelID, effort string) Request {
	return Request{
		Provider:  providerID,
		ModelID:   modelID,
		Effort:    effort,
		SessionID: "session-stable",
		Messages: []Message{
			{Role: "system", Content: "system"},
			{Role: "user", Content: "brief"},
			{Role: "assistant", Content: "", ReasoningContent: "plan", ToolCalls: []ToolCall{{
				ID: "call-1", Function: ToolCallFunction{Name: "read", Arguments: `{"path":"x"}`},
			}}},
			{Role: "tool", ToolCallID: "call-1", Content: `{"ok":true}`},
		},
		Tools: []Tool{{Type: "function", Function: ToolFunction{Name: "read", Description: "read", Parameters: map[string]any{"type": "object"}}}},
	}
}

func TestOpenCodeWireCompatibility(t *testing.T) {
	bodyMap, err := buildChatBody(mustSpec(t, "opencode-go", "deepseek-v4.1-flash"), baseRequest("opencode-go", "deepseek-v4.1-flash", "max"), "max")
	if err != nil {
		t.Fatal(err)
	}
	if bodyMap["model"] != "deepseek-v4.1-flash" || bodyMap["reasoning_effort"] != "max" ||
		bodyMap["stream"] != true || bodyMap["tool_choice"] != nil {
		t.Fatalf("opencode body = %#v", bodyMap)
	}
	opts := bodyMap["stream_options"].(map[string]any)
	if opts["include_usage"] != true {
		t.Fatalf("stream_options = %#v", opts)
	}
	msgs := bodyMap["messages"].([]map[string]any)
	system, _ := msgs[0]["content"].(string)
	if !strings.Contains(system, "<available_tools>") || !strings.Contains(system, "- read: read") || !strings.Contains(system, "Total tools: 1.") {
		t.Fatalf("system tool manifest = %q", system)
	}
	assistant := msgs[2]
	if assistant["content"] != "." || assistant["reasoning_content"] != "plan" {
		t.Fatalf("assistant replay = %#v", assistant)
	}
	call := assistant["tool_calls"].([]map[string]any)[0]
	if call["type"] != "function" {
		t.Fatalf("tool call type = %#v", call)
	}
}

func TestKimiWireCompatibility(t *testing.T) {
	bodyMap, err := buildChatBody(mustSpec(t, "kimi-code", "k3.1-pro"), baseRequest("kimi-code", "k3.1-pro", ""), "high")
	if err != nil {
		t.Fatal(err)
	}
	if bodyMap["tool_choice"] != "auto" || bodyMap["reasoning_effort"] != "high" {
		t.Fatalf("kimi body = %#v", bodyMap)
	}
	assistant := bodyMap["messages"].([]map[string]any)[2]
	if assistant["content"] != nil {
		t.Fatalf("kimi empty tool content should be null: %#v", assistant["content"])
	}
}

func mustSpec(t *testing.T, providerID, modelID string) Spec {
	t.Helper()
	s, ok := Lookup(providerID, modelID)
	if !ok {
		t.Fatalf("missing spec %s/%s", providerID, modelID)
	}
	return s
}

func TestClientHeadersAuthAndProviderDifferences(t *testing.T) {
	sse := "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\n\n" +
		"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"prompt_tokens_details\":{\"cached_tokens\":3}}}\n\n" +
		"data: [DONE]\n\n"
	for _, tc := range []struct {
		provider, model, effort, key, session string
		wantToolChoice                        bool
	}{
		{"opencode-go", "deepseek-v4.1-flash", "max", "opencode-secret", "sess-a", false},
		{"kimi-code", "k3.1-pro", "", "kimi-secret", "sess-b", true},
	} {
		rt := &recordingTransport{body: sse}
		client := New(map[string]string{tc.provider: tc.key}, &http.Client{Transport: rt})
		reqBody := baseRequest(tc.provider, tc.model, tc.effort)
		reqBody.SessionID = tc.session
		out, err := client.Stream(context.Background(), reqBody, nil)
		if err != nil {
			t.Fatalf("%s stream: %v", tc.provider, err)
		}
		if out.Message.Content != "ok" || out.FinishReason != "stop" || !out.Usage.Reported ||
			out.Usage.PromptTokens != 7 || out.Usage.CompletionTokens != 2 || out.Usage.CacheHitTokens != 3 {
			t.Fatalf("%s result = %+v", tc.provider, out)
		}
		req := rt.requests[0]
		if req.Headers.Get("Authorization") != "Bearer "+tc.key || req.Headers.Get("User-Agent") != "KaiwuCraft/0.1" ||
			req.Headers.Get("Content-Type") != "application/json" || req.Headers.Get("Accept") != "text/event-stream" {
			t.Fatalf("%s headers = %#v", tc.provider, req.Headers)
		}
		if tc.provider == "opencode-go" && req.Headers.Get("x-opencode-session") != tc.session {
			t.Fatalf("session header = %q", req.Headers.Get("x-opencode-session"))
		}
		if tc.provider == "kimi-code" && req.Headers.Get("x-opencode-session") != "" {
			t.Fatalf("kimi unexpected session header: %#v", req.Headers)
		}
		body := req.Body
		if body["reasoning_effort"] != map[bool]string{true: "high", false: "max"}[tc.provider == "kimi-code"] {
			t.Fatalf("%s effort body = %#v", tc.provider, body["reasoning_effort"])
		}
		_, hasChoice := body["tool_choice"]
		if hasChoice != tc.wantToolChoice {
			t.Fatalf("%s tool_choice presence = %v body=%#v", tc.provider, hasChoice, body)
		}
	}
}

func TestProviderRegistryFixedAllowlist(t *testing.T) {
	providers := Providers()
	if len(providers) != 2 ||
		providers[0] != (ProviderInfo{ID: "kimi-code", Name: "Kimi Code"}) ||
		providers[1] != (ProviderInfo{ID: "opencode-go", Name: "OpenCode Go"}) {
		t.Fatalf("providers = %+v", providers)
	}
	providers[0].Name = "mutated"
	if again := Providers(); again[0].Name != "Kimi Code" {
		t.Fatalf("Providers exposes mutable registry: %+v", again)
	}
	for _, id := range []string{"kimi-code", "opencode-go"} {
		if _, ok := LookupProvider(id); !ok {
			t.Fatalf("LookupProvider(%q) failed", id)
		}
	}
	for _, id := range []string{"", "acme", "kimi-code/extra"} {
		if _, ok := LookupProvider(id); ok {
			t.Fatalf("LookupProvider(%q) unexpectedly succeeded", id)
		}
	}
}

func TestMissingCredentialsAndUnsupportedModel(t *testing.T) {
	t.Setenv("COLLAB_OPENCODE_GO_API_KEY", "env-key-must-be-ignored")
	t.Setenv("COLLAB_KIMI_CODE_API_KEY", "env-kimi-must-be-ignored")
	rt := &recordingTransport{}
	client := New(nil, &http.Client{Transport: rt})
	_, err := client.Stream(context.Background(), baseRequest("opencode-go", "deepseek-v4.1-flash", "high"), nil)
	if !errors.Is(err, ErrNotConfigured) || strings.Contains(err.Error(), "env-key-must-be-ignored") {
		t.Fatalf("missing key err = %v", err)
	}
	if !strings.Contains(err.Error(), "config.json") || !strings.Contains(err.Error(), "restart Node") ||
		strings.Contains(err.Error(), "mobile app") || strings.Contains(err.Error(), "Node Config") {
		t.Fatalf("missing key guidance = %v", err)
	}
	if _, err := client.Stream(context.Background(), Request{Provider: "acme", ModelID: "x"}, nil); err == nil || !strings.Contains(err.Error(), "not supported") {
		t.Fatalf("unsupported model err = %v", err)
	}
	if len(rt.requests) != 0 {
		t.Fatalf("unexpected network request before validation: %d", len(rt.requests))
	}
}

func TestClientDynamicKeyLookupAndResolutionErrors(t *testing.T) {
	t.Setenv("COLLAB_OPENCODE_GO_API_KEY", "env-key-must-be-ignored")
	sse := "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\n\n" +
		"data: [DONE]\n\n"
	rt := &recordingTransport{body: sse}
	current := ""
	var lookupErr error
	calls := 0
	client := NewWithKeyLookup(func(providerID string) (string, error) {
		calls++
		if providerID != "opencode-go" {
			return "", errors.New("unexpected provider " + providerID)
		}
		if lookupErr != nil {
			return "", lookupErr
		}
		return current, nil
	}, &http.Client{Transport: rt})
	req := baseRequest("opencode-go", "deepseek-v4.1-flash", "high")

	if _, err := client.Stream(context.Background(), req, nil); !errors.Is(err, ErrNotConfigured) {
		t.Fatalf("unconfigured err = %v", err)
	}
	if len(rt.requests) != 0 {
		t.Fatalf("unconfigured client made request: %d", len(rt.requests))
	}
	current = "first-local-key"
	if _, err := client.Stream(context.Background(), req, nil); err != nil {
		t.Fatalf("first stream: %v", err)
	}
	current = "  second-local-key  "
	if _, err := client.Stream(context.Background(), req, nil); err != nil {
		t.Fatalf("second stream: %v", err)
	}
	if len(rt.requests) != 2 ||
		rt.requests[0].Headers.Get("Authorization") != "Bearer first-local-key" ||
		rt.requests[1].Headers.Get("Authorization") != "Bearer second-local-key" {
		t.Fatalf("dynamic auth headers = %+v", rt.requests)
	}

	lookupErr = errors.New("provider credential encryption key is missing")
	_, err := client.Stream(context.Background(), req, nil)
	if !errors.Is(err, ErrCredentialsUnavailable) || !strings.Contains(err.Error(), "key is missing") {
		t.Fatalf("lookup failure err = %v", err)
	}
	errText := err.Error()
	for _, secret := range []string{"first-local-key", "second-local-key", "env-key-must-be-ignored"} {
		if strings.Contains(errText, secret) {
			t.Fatalf("lookup error leaked secret %q: %s", secret, errText)
		}
	}
	if len(rt.requests) != 2 {
		t.Fatalf("lookup failure made request: %d", len(rt.requests))
	}
	if calls != 4 {
		t.Fatalf("lookup calls = %d, want 4", calls)
	}
}

func TestSSEFragmentedToolCallsNullsReasoningAndLateUsage(t *testing.T) {
	payload := strings.Join([]string{
		`data: {"choices":[{"delta":{"reasoning_content":"Think "}}]}`,
		``,
		`data: {"choices":[{"delta":{"reasoning_content":"more","content":null,"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"read","arguments":""}}]}}]}`,
		``,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"type":"function","function":{"name":null,"arguments":"{\"path\":"}}]}}]}`,
		``,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"function":{"name":null,"arguments":"\"a.txt\"}"}}]}}]}`,
		``,
		`data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_2","function":{"name":"list","arguments":"{}"}}]}}]}`,
		``,
		`data: {"choices":[{"delta":null,"finish_reason":"tool_calls"}],"usage":null,"error":null}`,
		``,
		`data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":5,"prompt_cache_hit_tokens":4}}`,
		``,
		`data: [DONE]`,
		``,
	}, "\n")
	var outputs int
	res, err := parseSSE(strings.NewReader(payload), func() { outputs++ })
	if err != nil {
		t.Fatal(err)
	}
	if outputs != 1 {
		t.Fatalf("output callback count = %d", outputs)
	}
	if res.Message.Content != "" || res.Message.ReasoningContent != "Think more" || res.FinishReason != "tool_calls" {
		t.Fatalf("message = %+v finish=%q", res.Message, res.FinishReason)
	}
	if len(res.Message.ToolCalls) != 2 || res.Message.ToolCalls[0].ID != "call_1" ||
		res.Message.ToolCalls[0].Function.Name != "read" ||
		res.Message.ToolCalls[0].Function.Arguments != `{"path":"a.txt"}` ||
		res.Message.ToolCalls[1].ID != "call_2" {
		t.Fatalf("calls = %+v", res.Message.ToolCalls)
	}
	if !res.Usage.Reported || res.Usage.PromptTokens != 12 || res.Usage.CompletionTokens != 5 || res.Usage.CacheHitTokens != 4 {
		t.Fatalf("usage = %+v", res.Usage)
	}
}

type chunkReader struct {
	data []byte
	pos  int
}

func (r *chunkReader) Read(p []byte) (int, error) {
	if r.pos >= len(r.data) {
		return 0, io.EOF
	}
	// One byte at a time exercises line/event reassembly across arbitrary reads.
	if len(p) > 1 {
		p = p[:1]
	}
	p[0] = r.data[r.pos]
	r.pos++
	return 1, nil
}

func TestSSEChunkedCRLFAndOversizeLine(t *testing.T) {
	raw := "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\r\n\r\ndata: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\r\n\r\ndata: [DONE]\r\n\r\n"
	res, err := parseSSE(&chunkReader{data: []byte(raw)}, nil)
	if err != nil || res.Message.Content != "hi" || res.FinishReason != "stop" {
		t.Fatalf("chunked SSE = %+v err=%v", res, err)
	}
	huge := "data: " + strings.Repeat("x", maxEventLineBytes+10) + "\n\n"
	if _, err := parseSSE(strings.NewReader(huge), nil); err == nil || !strings.Contains(err.Error(), "maximum length") {
		t.Fatalf("oversize SSE line err = %v", err)
	}
}

func TestSSERequiresFinishReasonForCleanEOFAndDone(t *testing.T) {
	rejected := []struct {
		name    string
		payload string
	}{
		{
			name:    "text-only EOF without finish_reason",
			payload: "data: {\"choices\":[{\"delta\":{\"content\":\"partial answer\"}}]}\n",
		},
		{
			name:    "partial tool JSON EOF without finish_reason",
			payload: "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"write\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\"\"}}]}}]}\n",
		},
		{
			name: "DONE without finish_reason",
			payload: "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n" +
				"data: [DONE]\n\n",
		},
	}
	for _, tc := range rejected {
		t.Run(tc.name, func(t *testing.T) {
			var outputs int
			res, err := parseSSE(strings.NewReader(tc.payload), func() { outputs++ })
			if err == nil || !strings.Contains(err.Error(), "finish_reason") {
				t.Fatalf("truncated stream accepted: res=%+v err=%v", res, err)
			}
			if strings.Contains(strings.Join([]string{res.Message.Content}, ""), "tool") || len(res.Message.ToolCalls) != 0 {
				t.Fatalf("truncated stream returned executable output: %+v", res)
			}
		})
	}
	// Valid completion with explicit finish_reason remains accepted.
	valid := "data: {\"choices\":[{\"delta\":{\"content\":\"complete\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\n\n" +
		"data: [DONE]\n\n"
	res, err := parseSSE(strings.NewReader(valid), nil)
	if err != nil || res.Message.Content != "complete" || res.FinishReason != "stop" {
		t.Fatalf("valid SSE = %+v err=%v", res, err)
	}
}

func TestSSEErrorsMalformedAndBounds(t *testing.T) {
	if _, err := parseSSE(strings.NewReader("data: {\"choices\":[],\"error\":{\"message\":\"rate limited\"}}\n\n"), nil); err == nil || !strings.Contains(err.Error(), "rate limited") {
		t.Fatalf("stream error = %v", err)
	}
	if _, err := parseSSE(strings.NewReader("data: {not-json}\n\n"), nil); err == nil {
		t.Fatalf("malformed stream accepted")
	}
	if _, err := parseSSE(strings.NewReader(`data: {"choices":[{"delta":{"tool_calls":[{"index":999,"id":"x","function":{"name":"read","arguments":"{}"}}]}}]}`+"\n\n"), nil); err == nil {
		t.Fatalf("out-of-range tool index accepted")
	}
}

type cancelBody struct {
	ctx  context.Context
	once sync.Once
	ch   chan struct{}
}

func newCancelBody(ctx context.Context) *cancelBody {
	return &cancelBody{ctx: ctx, ch: make(chan struct{})}
}
func (b *cancelBody) Read(p []byte) (int, error) {
	select {
	case <-b.ctx.Done():
		return 0, b.ctx.Err()
	case <-b.ch:
		return 0, io.EOF
	case <-time.After(30 * time.Second):
		return 0, errors.New("test timeout")
	}
}
func (b *cancelBody) Close() error {
	b.once.Do(func() { close(b.ch) })
	return nil
}

func TestClientCancellationClosesRequestBody(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	closed := make(chan struct{})
	client := New(map[string]string{"opencode-go": "k"}, &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
		body := &cancelBody{ctx: req.Context(), ch: make(chan struct{})}
		go func() {
			<-req.Context().Done()
			body.Close()
			close(closed)
		}()
		return &http.Response{
			StatusCode: 200,
			Header:     http.Header{"Content-Type": []string{"text/event-stream"}},
			Body:       body,
			Request:    req,
		}, nil
	})})
	done := make(chan error, 1)
	go func() {
		_, err := client.Stream(ctx, baseRequest("opencode-go", "deepseek-v4.1-flash", "high"), nil)
		done <- err
	}()
	time.Sleep(20 * time.Millisecond)
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("cancel err = %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Stream did not return after cancellation")
	}
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("request body was not closed after cancellation")
	}
}

func TestClientHTTPErrorAndRedirectDoNotLeakCredentials(t *testing.T) {
	for _, status := range []int{401, 302} {
		rt := &recordingTransport{status: status, body: `{"error":{"message":"bad key super-secret echoed"}}`}
		client := New(map[string]string{"kimi-code": "super-secret"}, &http.Client{Transport: rt})
		_, err := client.Stream(context.Background(), baseRequest("kimi-code", "k3.1-pro", "high"), nil)
		if err == nil || strings.Contains(err.Error(), "super-secret") {
			t.Fatalf("status %d err = %v", status, err)
		}
		if status == 401 && !strings.Contains(err.Error(), "bad key [redacted]") {
			t.Fatalf("status %d lost provider error context: %v", status, err)
		}
		if status == 302 && !strings.Contains(err.Error(), "redirects are not allowed") {
			t.Fatalf("redirect error = %v", err)
		}
	}
	// The client itself must refuse redirects even with a custom base client.
	client := New(map[string]string{"kimi-code": "key"}, &http.Client{})
	if client.http.CheckRedirect == nil || client.http.CheckRedirect(nil, nil) != http.ErrUseLastResponse {
		t.Fatal("redirects are not refused")
	}
}

func TestSSEGenerationTimingMeasuresFirstToLastOutputFragment(t *testing.T) {
	base := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	timestamps := []time.Time{
		base,
		base.Add(300 * time.Millisecond),
		base.Add(1 * time.Second),
	}
	calls := 0
	clock := func() time.Time {
		if calls >= len(timestamps) {
			t.Fatalf("clock called more than once per output fragment")
		}
		at := timestamps[calls]
		calls++
		return at
	}
	sse := "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"plan\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"content\":\"lo\"},\"finish_reason\":\"stop\"}]}\n\n" +
		"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\n" +
		"data: [DONE]\n\n"
	onOutputCalls := 0
	result, err := parseSSEWithClock(strings.NewReader(sse), func() { onOutputCalls++ }, clock)
	if err != nil {
		t.Fatal(err)
	}
	if onOutputCalls != 1 {
		t.Fatalf("onOutput calls = %d", onOutputCalls)
	}
	if result.GenerationMs != 1000 {
		t.Fatalf("GenerationMs = %d, want 1000 (first to last output fragment)", result.GenerationMs)
	}
	if !result.Usage.Reported || result.Usage.CompletionTokens != 2 {
		t.Fatalf("usage = %+v", result.Usage)
	}

	// No output fragments or a single output fragment has no measurable interval.
	single := "data: {\"choices\":[{\"delta\":{\"content\":\"one\"},\"finish_reason\":\"stop\"}]}\n\n" +
		"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n\n" +
		"data: [DONE]\n\n"
	one, err := parseSSEWithClock(strings.NewReader(single), nil, func() time.Time { return base })
	if err != nil {
		t.Fatal(err)
	}
	if one.GenerationMs != 0 {
		t.Fatalf("single fragment GenerationMs = %d, want 0", one.GenerationMs)
	}
}
