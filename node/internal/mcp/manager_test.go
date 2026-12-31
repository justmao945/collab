package mcp

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"

	"collab/node/internal/config"
)

func TestMCPHelperProcess(t *testing.T) {
	if os.Getenv("GO_WANT_MCP_HELPER") != "1" {
		return
	}
	runFakeStdioServer()
	os.Exit(0)
}

func runFakeStdioServer() {
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64<<10), 1<<20)
	enc := json.NewEncoder(os.Stdout)
	write := func(v any) { _ = enc.Encode(v) }
	for scanner.Scan() {
		line := scanner.Bytes()
		var req struct {
			JSONRPC string          `json:"jsonrpc"`
			ID      json.RawMessage `json:"id"`
			Method  string          `json:"method"`
			Params  json.RawMessage `json:"params"`
		}
		if err := json.Unmarshal(line, &req); err != nil {
			continue
		}
		if req.Method == "notifications/initialized" {
			continue
		}
		var params map[string]any
		_ = json.Unmarshal(req.Params, &params)
		result := func(v any) {
			write(map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "result": v})
		}
		switch req.Method {
		case "initialize":
			result(map[string]any{
				"protocolVersion": "2025-06-18", "capabilities": map[string]any{},
				"serverInfo": map[string]any{"name": "fake", "version": "1"},
			})
		case "tools/list":
			cursor, _ := params["cursor"].(string)
			if cursor == "" {
				desc := "echo " + os.Getenv("FAKE_SECRET")
				result(map[string]any{
					"nextCursor": "page2",
					"tools": []any{
						map[string]any{"name": "echo", "description": desc, "inputSchema": map[string]any{"type": "object"}},
						map[string]any{"name": "no_schema", "description": "no schema"},
						map[string]any{"name": "too_long", "description": strings.Repeat("d", 1025)},
					},
				})
			} else {
				result(map[string]any{
					"tools": []any{
						map[string]any{"name": "image", "description": "image", "inputSchema": "string"},
						map[string]any{"name": "huge_schema", "description": "huge", "inputSchema": map[string]any{"x": strings.Repeat("s", 17<<10)}},
						map[string]any{"name": "is_error", "description": "error"},
						map[string]any{"name": "huge", "description": "huge result"},
						map[string]any{"name": "rpc_error", "description": "rpc error"},
					},
				})
			}
		case "tools/call":
			name, _ := params["name"].(string)
			args, _ := params["arguments"].(map[string]any)
			switch name {
			case "echo":
				cwd, _ := os.Getwd()
				text := fmt.Sprintf("echo:%v secret=%s cwd=%s", args["text"], os.Getenv("FAKE_SECRET"), cwd)
				result(map[string]any{"content": []any{map[string]any{"type": "text", "text": text}}})
			case "image":
				result(map[string]any{"content": []any{map[string]any{"type": "image", "data": "abc"}}})
			case "is_error":
				result(map[string]any{"isError": true, "content": []any{map[string]any{"type": "text", "text": "boom"}}})
			case "huge":
				result(map[string]any{"content": []any{map[string]any{"type": "text", "text": strings.Repeat("x", 70000)}}})
			case "rpc_error":
				write(map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "error": map[string]any{"code": -32000, "message": strings.Repeat("e", 5000)}})
			default:
				result(map[string]any{"content": []any{}})
			}
		default:
			write(map[string]any{"jsonrpc": "2.0", "id": json.RawMessage(req.ID), "error": map[string]any{"code": -32601, "message": "method not found"}})
		}
	}
}

func TestManagerStdioEnsureCallAndRedaction(t *testing.T) {
	dataDir := t.TempDir()
	cfg := &config.MCPConfig{Servers: []config.MCPServerConfig{{
		ID: "fake", Type: "stdio", Command: os.Args[0],
		Args:      []string{"-test.run=^TestMCPHelperProcess$"},
		Env:       map[string]string{"GO_WANT_MCP_HELPER": "1", "FAKE_SECRET": "supersecretvalue"},
		TimeoutMs: new(5000),
	}}}
	m := New(cfg, dataDir, func(string, string, string) {})
	defer m.Shutdown()
	cat, err := m.Ensure(context.Background(), []string{"fake"})
	if err != nil {
		t.Fatalf("Ensure: %v", err)
	}
	if cat.ConfigHash == "" || len(cat.Servers) != 1 || cat.Servers[0].ID != "fake" {
		t.Fatalf("unexpected catalog: %+v", cat)
	}
	tools := map[string]RawTool{}
	for _, tool := range cat.Servers[0].Tools {
		tools[tool.Name] = tool
	}
	if len(tools) != 6 {
		t.Fatalf("want 6 valid tools, got %d: %+v", len(tools), tools)
	}
	if _, ok := tools["too_long"]; ok {
		t.Fatal("invalid description tool was not dropped")
	}
	if _, ok := tools["huge_schema"]; ok {
		t.Fatal("oversize schema tool was not dropped")
	}
	if strings.Contains(tools["echo"].Description, "supersecretvalue") || !strings.Contains(tools["echo"].Description, "[redacted]") {
		t.Fatalf("description was not redacted: %q", tools["echo"].Description)
	}
	if len(tools["no_schema"].InputSchema) != 0 {
		t.Fatalf("missing schema should be empty object: %+v", tools["no_schema"].InputSchema)
	}
	if len(tools["image"].InputSchema) != 0 {
		t.Fatalf("non-object schema should be empty object: %+v", tools["image"].InputSchema)
	}

	res := m.CallTool(context.Background(), "fake", "echo", json.RawMessage(`{"text":"hi"}`))
	if res.IsError || !strings.Contains(res.Content, "echo:hi") {
		t.Fatalf("echo call: %+v", res)
	}
	if strings.Contains(res.Content, "supersecretvalue") || !strings.Contains(res.Content, "[redacted]") {
		t.Fatalf("result was not redacted: %q", res.Content)
	}
	expectedCwd := dataDir + "/mcp/fake"
	if !strings.Contains(res.Content, "cwd="+expectedCwd) {
		t.Fatalf("default cwd not used: %q", res.Content)
	}
	res = m.CallTool(context.Background(), "fake", "image", json.RawMessage(`{}`))
	if res.Content != "[unsupported MCP content: image]" {
		t.Fatalf("non-text content: %q", res.Content)
	}
	res = m.CallTool(context.Background(), "fake", "is_error", json.RawMessage(`{}`))
	if !res.IsError || res.Content != "boom" {
		t.Fatalf("isError call: %+v", res)
	}
	res = m.CallTool(context.Background(), "fake", "huge", json.RawMessage(`{}`))
	if len(res.Content) > maxResultTextBytes || !strings.Contains(res.Content, "[truncated]") {
		t.Fatalf("huge result not truncated: len=%d", len(res.Content))
	}
	res = m.CallTool(context.Background(), "fake", "rpc_error", json.RawMessage(`{}`))
	if !res.IsError || len(res.Content) > maxErrorTextBytes || !strings.Contains(res.Content, "[truncated]") {
		t.Fatalf("rpc error not truncated: len=%d err=%v", len(res.Content), res.IsError)
	}
	res = m.CallTool(context.Background(), "fake", "echo", json.RawMessage(`{"text":"`+strings.Repeat("a", maxCallArgsBytes)+`"}`))
	if !res.IsError || !strings.Contains(res.Content, "65536") {
		t.Fatalf("oversize args not rejected: %+v", res)
	}
}

func TestManagerServerFailureIsBoundedAndCooledDown(t *testing.T) {
	m := New(&config.MCPConfig{Servers: []config.MCPServerConfig{{
		ID: "broken", Type: "stdio", Command: "/nonexistent/mcp-binary-xyz",
	}}}, t.TempDir(), func(string, string, string) {})
	defer m.Shutdown()
	_, err := m.Ensure(context.Background(), []string{"broken"})
	if err == nil || !strings.Contains(err.Error(), "broken") || !strings.Contains(err.Error(), PhaseConnect) {
		t.Fatalf("want bounded server error, got %v", err)
	}
	if !strings.Contains(err.Error(), `"broken"`) {
		t.Fatalf("error should name server id: %v", err)
	}
	if _, ok := err.(*ServerError); !ok {
		t.Fatalf("want *ServerError, got %T", err)
	}
	if strings.Contains(err.Error(), "/nonexistent") {
		t.Fatalf("error leaked command path: %v", err)
	}
	_, err2 := m.Ensure(context.Background(), []string{"broken"})
	if err2 == nil || !strings.Contains(err2.Error(), PhaseConnect) {
		t.Fatalf("cooldown failure changed: %v", err2)
	}
	if _, err := m.Ensure(context.Background(), []string{"unknown"}); err == nil || !strings.Contains(err.Error(), "unknown") {
		t.Fatalf("unknown server: %v", err)
	}
}

func TestManagerHTTPTransportWithSSEAndRedaction(t *testing.T) {
	t.Setenv("HTTP_TOKEN", "tokentoken")
	var mu sync.Mutex
	seenSession := false
	seenProtocol := false
	seenAuth := ""
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params json.RawMessage `json:"params"`
		}
		dec := json.NewDecoder(r.Body)
		if err := dec.Decode(&req); err != nil {
			http.Error(w, "bad", 400)
			return
		}
		mu.Lock()
		if r.Header.Get("Mcp-Session-Id") == "sess-123" {
			seenSession = true
		}
		if r.Header.Get("MCP-Protocol-Version") == "2025-06-18" {
			seenProtocol = true
		}
		if r.Header.Get("Authorization") != "" {
			seenAuth = r.Header.Get("Authorization")
		}
		mu.Unlock()
		switch req.Method {
		case "initialize":
			w.Header().Set("Mcp-Session-Id", "sess-123")
			w.Header().Set("Content-Type", "application/json")
			_, _ = fmt.Fprintf(w, `{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"h","version":"1"}}}`, req.ID)
		case "notifications/initialized":
			w.WriteHeader(http.StatusAccepted)
		case "tools/list":
			w.Header().Set("Content-Type", "application/json")
			_, _ = fmt.Fprintf(w, `{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"echo","description":"http echo","inputSchema":{"type":"object"}}]}}`, req.ID)
		case "tools/call":
			w.Header().Set("Content-Type", "text/event-stream")
			var params struct {
				Arguments map[string]any `json:"arguments"`
			}
			_ = json.Unmarshal(req.Params, &params)
			text := fmt.Sprintf("auth=%s text=%v", r.Header.Get("Authorization"), params.Arguments["text"])
			payload, _ := json.Marshal(map[string]any{
				"jsonrpc": "2.0", "id": json.RawMessage(req.ID),
				"result": map[string]any{"content": []any{map[string]any{"type": "text", "text": text}}},
			})
			_, _ = fmt.Fprintf(w, ": keepalive\n\nevent: message\ndata: %s\n\n", payload)
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	cfg := &config.MCPConfig{Servers: []config.MCPServerConfig{{
		ID: "httpfake", Type: "http", URL: server.URL,
		Headers: map[string]string{"Authorization": "Bearer ${HTTP_TOKEN}"},
	}}}
	m := New(cfg, t.TempDir(), func(string, string, string) {})
	defer m.Shutdown()
	cat, err := m.Ensure(context.Background(), []string{"httpfake"})
	if err != nil {
		t.Fatalf("Ensure: %v", err)
	}
	if len(cat.Servers) != 1 || len(cat.Servers[0].Tools) != 1 || cat.Servers[0].Tools[0].Name != "echo" {
		t.Fatalf("unexpected http catalog: %+v", cat)
	}
	res := m.CallTool(context.Background(), "httpfake", "echo", json.RawMessage(`{"text":"hello"}`))
	if res.IsError || !strings.Contains(res.Content, "text=hello") {
		t.Fatalf("http call: %+v", res)
	}
	if strings.Contains(res.Content, "tokentoken") || !strings.Contains(res.Content, "[redacted]") {
		t.Fatalf("http header secret not redacted: %q", res.Content)
	}
	mu.Lock()
	defer mu.Unlock()
	if !seenSession || !seenProtocol || seenAuth != "Bearer tokentoken" {
		t.Fatalf("http headers missing: session=%v protocol=%v auth=%q", seenSession, seenProtocol, seenAuth)
	}
}
