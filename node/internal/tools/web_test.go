package tools

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func newWebRegistry(t *testing.T, web *WebOptions) *Registry {
	t.Helper()
	reg, err := NewWithOptions(t.TempDir(), DefaultLimits(), Options{Web: web})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reg.Close() })
	return reg
}

func TestWebFetchExtractionLimitsAndRedirectRefusal(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/page":
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write([]byte(`<html><head><style>.x{color:red}</style><script>evil()</script></head>
<body><!-- comment --><h1>Hello &amp; <b>world</b></h1><p>second   line</p></body></html>`))
		case "/big":
			w.Header().Set("Content-Type", "text/plain")
			_, _ = w.Write([]byte(strings.Repeat("x", 5000)))
		case "/redirect":
			http.Redirect(w, r, "http://example.com/elsewhere", http.StatusFound)
		case "/slow":
			select {
			case <-r.Context().Done():
			case <-time.After(2 * time.Second):
			}
		case "/bin":
			w.Header().Set("Content-Type", "application/octet-stream")
			_, _ = w.Write([]byte{0, 1, 2})
		}
	}))
	defer srv.Close()
	reg := newWebRegistry(t, &WebOptions{FetchEnabled: true})
	ctx := context.Background()

	body, _ := runTool(t, reg, ctx, "web_fetch", map[string]any{"url": srv.URL + "/page"})
	if body["ok"] != true {
		t.Fatalf("fetch page = %v", body)
	}
	text, _ := body["text"].(string)
	if !strings.Contains(text, "Hello & world") || !strings.Contains(text, "second line") {
		t.Fatalf("extracted text = %q", text)
	}
	if strings.Contains(text, "evil") || strings.Contains(text, "color:red") || strings.Contains(text, "comment") {
		t.Fatalf("script/style/comment leaked into text: %q", text)
	}

	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": srv.URL + "/big", "maxBytes": 100})
	if body["ok"] != true || body["truncated"] != true || int(body["bytes"].(float64)) != 100 {
		t.Fatalf("bounded fetch = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": srv.URL + "/redirect"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "redirect") {
		t.Fatalf("non-https redirect = %v", body)
	}
	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": srv.URL + "/bin"})
	if body["ok"] != false {
		t.Fatalf("binary fetch accepted: %v", body)
	}
	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": "ftp://example.com/x"})
	if body["ok"] != false {
		t.Fatalf("non-http scheme accepted: %v", body)
	}
	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": "http://example.com/x"})
	if body["ok"] != false {
		t.Fatalf("non-loopback http accepted: %v", body)
	}

	oldTimeout := webToolTimeout
	webToolTimeout = 80 * time.Millisecond
	t.Cleanup(func() { webToolTimeout = oldTimeout })
	start := time.Now()
	body, _ = runTool(t, reg, ctx, "web_fetch", map[string]any{"url": srv.URL + "/slow"})
	if body["ok"] != false || time.Since(start) > 2*time.Second {
		t.Fatalf("slow fetch = %v elapsed=%v", body, time.Since(start))
	}
}

func TestWebSearchProvidersAndBounds(t *testing.T) {
	t.Run("brave", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("X-Subscription-Token") != "brave-secret" || r.URL.Query().Get("q") != "golang" {
				t.Errorf("brave request headers/query = %v %v", r.Header, r.URL.Query())
			}
			if r.URL.Path != "/res/v1/web/search" {
				t.Errorf("brave path = %s", r.URL.Path)
			}
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"web":{"results":[` +
				`{"title":"Go","url":"https://go.dev","description":"` + strings.Repeat("snippet ", 100) + `"},` +
				`{"title":"Two","url":"https://example.com","description":"second"}` +
				`]}}`))
		}))
		defer srv.Close()
		reg := newWebRegistry(t, &WebOptions{SearchProvider: "brave", SearchAPIKey: "brave-secret", SearchEndpoint: srv.URL})
		body, _ := runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "golang", "maxResults": 1})
		if body["ok"] != true {
			t.Fatalf("brave search = %v", body)
		}
		results := body["results"].([]any)
		if len(results) != 1 {
			t.Fatalf("results = %v", results)
		}
		first := results[0].(map[string]any)
		if first["title"] != "Go" || first["url"] != "https://go.dev" {
			t.Fatalf("result = %v", first)
		}
		if len([]rune(first["snippet"].(string))) > 300 {
			t.Fatalf("snippet not bounded: %d", len(first["snippet"].(string)))
		}
	})
	t.Run("tavily", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Method != http.MethodPost || r.URL.Path != "/search" || r.Header.Get("Authorization") != "Bearer tavily-secret" {
				t.Errorf("tavily request = %s %s %v", r.Method, r.URL.Path, r.Header)
			}
			var payload map[string]any
			_ = json.NewDecoder(r.Body).Decode(&payload)
			if payload["query"] != "q" || payload["max_results"] != float64(2) {
				t.Errorf("tavily payload = %v", payload)
			}
			_, _ = w.Write([]byte(`{"results":[{"title":"A","url":"https://a.example","content":"content a"}]}`))
		}))
		defer srv.Close()
		reg := newWebRegistry(t, &WebOptions{SearchProvider: "tavily", SearchAPIKey: "tavily-secret", SearchEndpoint: srv.URL})
		body, _ := runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "q", "maxResults": 2})
		if body["ok"] != true || body["provider"] != "tavily" {
			t.Fatalf("tavily search = %v", body)
		}
		results := body["results"].([]any)
		if len(results) != 1 || results[0].(map[string]any)["snippet"] != "content a" {
			t.Fatalf("tavily results = %v", results)
		}
	})
	t.Run("searxng", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path != "/search" || r.URL.Query().Get("format") != "json" || r.URL.Query().Get("q") != "q" {
				t.Errorf("searxng request = %s %v", r.URL.Path, r.URL.Query())
			}
			_, _ = w.Write([]byte(`{"results":[{"title":"S","url":"https://s.example","content":"searx snippet"}]}`))
		}))
		defer srv.Close()
		reg := newWebRegistry(t, &WebOptions{SearchProvider: "searxng", SearchEndpoint: srv.URL})
		body, _ := runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "q"})
		if body["ok"] != true || body["provider"] != "searxng" {
			t.Fatalf("searxng search = %v", body)
		}
		results := body["results"].([]any)
		if len(results) != 1 || results[0].(map[string]any)["snippet"] != "searx snippet" {
			t.Fatalf("searxng results = %v", results)
		}
		body, _ = runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "q", "maxResults": 11})
		if body["ok"] != false {
			t.Fatalf("maxResults 11 accepted: %v", body)
		}
		body, _ = runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "   "})
		if body["ok"] != false {
			t.Fatalf("empty query accepted: %v", body)
		}
	})
}

func TestWebSearchPerWorkerCallCapAndMissingConfig(t *testing.T) {
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		_, _ = w.Write([]byte(`{"results":[{"title":"X","url":"https://x.example","content":"x"}]}`))
	}))
	defer srv.Close()
	reg := newWebRegistry(t, &WebOptions{SearchProvider: "searxng", SearchEndpoint: srv.URL})
	for i := 0; i < MaxWebToolCalls; i++ {
		body, _ := runTool(t, reg, context.Background(), "web_search", map[string]any{"query": fmt.Sprintf("q%d", i)})
		if body["ok"] != true {
			t.Fatalf("call %d failed: %v", i, body)
		}
	}
	body, _ := runTool(t, reg, context.Background(), "web_search", map[string]any{"query": "over"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "limit") {
		t.Fatalf("call cap not enforced: %v", body)
	}
	if calls.Load() != MaxWebToolCalls {
		t.Fatalf("upstream calls = %d, want %d", calls.Load(), MaxWebToolCalls)
	}
	// Missing search config yields a bounded failure and no search tool.
	plain := newWebRegistry(t, &WebOptions{})
	body, _ = runTool(t, plain, context.Background(), "web_search", map[string]any{"query": "x"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "not configured") {
		t.Fatalf("unconfigured search = %v", body)
	}
	// Missing API key is rejected without leaking anything.
	noKey := newWebRegistry(t, &WebOptions{SearchProvider: "brave"})
	body, _ = runTool(t, noKey, context.Background(), "web_search", map[string]any{"query": "x"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "API key") {
		t.Fatalf("missing key = %v", body)
	}
}
