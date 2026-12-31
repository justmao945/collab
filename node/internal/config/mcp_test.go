package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestValidateMCPConfig(t *testing.T) {
	validStdio := MCPConfig{Servers: []MCPServerConfig{{
		ID: "local", Type: "stdio", Command: "/bin/echo", Args: []string{"hi"},
		Env: map[string]string{"TOKEN": "${TOKEN:-fallback}"}, Cwd: "/tmp",
	}}}
	if err := validateMCPConfig(&validStdio); err != nil {
		t.Fatalf("valid stdio rejected: %v", err)
	}
	if !validStdio.Servers[0].IsEnabled() || validStdio.Servers[0].TimeoutMillis() != DefaultMCPTimeoutMs {
		t.Fatalf("defaults not normalized: %+v", validStdio.Servers[0])
	}
	validHTTP := MCPConfig{Servers: []MCPServerConfig{{
		ID: "remote", Type: "http", URL: "http://127.0.0.1:8080/mcp",
		Headers: map[string]string{"Authorization": "Bearer ${API_KEY}"},
		Enabled: new(false), TimeoutMs: new(5000),
	}}}
	if err := validateMCPConfig(&validHTTP); err != nil {
		t.Fatalf("valid loopback http rejected: %v", err)
	}
	placeholder := MCPConfig{Servers: []MCPServerConfig{
		{ID: "phttp", Type: "http", URL: "${MCP_URL}"},
		{ID: "pstdio", Type: "stdio", Command: "${MCP_CMD}", Cwd: "${HOME}/mcp-work"},
	}}
	if err := validateMCPConfig(&placeholder); err != nil {
		t.Fatalf("valid placeholder config rejected: %v", err)
	}
	badPlaceholder := MCPConfig{Servers: []MCPServerConfig{{ID: "badurl", Type: "http", URL: "http://example.com/${PATHSEG}"}}}
	if err := validateMCPConfig(&badPlaceholder); err == nil || !strings.Contains(err.Error(), "loopback") {
		t.Fatalf("non-loopback http placeholder URL should fail, got %v", err)
	}
	bad := []struct {
		name string
		cfg  MCPConfig
		want string
	}{
		{"too many", MCPConfig{Servers: make([]MCPServerConfig, 17)}, "at most 16"},
		{"bad id", MCPConfig{Servers: []MCPServerConfig{{ID: "Bad_ID", Type: "stdio", Command: "x"}}}, "id is invalid"},
		{"duplicate id", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x"}, {ID: "a", Type: "stdio", Command: "x"}}}, "duplicate"},
		{"bad type", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "sse", Command: "x"}}}, "type"},
		{"timeout low", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", TimeoutMs: new(999)}}}, "timeoutMs"},
		{"timeout high", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", TimeoutMs: new(600001)}}}, "timeoutMs"},
		{"stdio url", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", URL: "https://x"}}}, "not allowed"},
		{"stdio headers", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Headers: map[string]string{}}}}, "not allowed"},
		{"stdio no command", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio"}}}, "command is required"},
		{"stdio nul command", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "a\x00b"}}}, "command"},
		{"stdio args count", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Args: make([]string, 65)}}}, "at most 64"},
		{"stdio args total", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Args: []string{strings.Repeat("a", 4096), strings.Repeat("b", 4096), strings.Repeat("c", 4096), strings.Repeat("d", 4096), "e"}}}}, "total size"},
		{"stdio bad env name", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Env: map[string]string{"1BAD": "v"}}}}, "env"},
		{"stdio big env", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Env: map[string]string{"A": strings.Repeat("a", 8193)}}}}, "env"},
		{"stdio relative cwd", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "stdio", Command: "x", Cwd: "rel"}}}, "absolute"},
		{"http no url", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http"}}}, "url is required"},
		{"http insecure", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "http://example.com/mcp"}}}, "https"},
		{"http userinfo", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://u:p@example.com/mcp"}}}, "userinfo"},
		{"http fragment", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp#frag"}}}, "fragment"},
		{"http command", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp", Command: "x"}}}, "not allowed"},
		{"http hop header", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp", Headers: map[string]string{"Connection": "keep-alive"}}}}, "forbidden"},
		{"http dup header", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp", Headers: map[string]string{"Authorization": "a", "authorization": "b"}}}}, "duplicate"},
		{"http bad token", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp", Headers: map[string]string{"Bad Header": "v"}}}}, "invalid name"},
		{"http crlf header", MCPConfig{Servers: []MCPServerConfig{{ID: "a", Type: "http", URL: "https://example.com/mcp", Headers: map[string]string{"X": "a\nb"}}}}, "headers"},
	}
	for _, tc := range bad {
		t.Run(tc.name, func(t *testing.T) {
			err := validateMCPConfig(&tc.cfg)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("want error containing %q, got %v", tc.want, err)
			}
		})
	}
}

func TestAgentsBuiltinMCPReferences(t *testing.T) {
	mcpCfg := &MCPConfig{Servers: []MCPServerConfig{{ID: "local", Type: "stdio", Command: "x"}}}
	if err := validateMCPConfig(mcpCfg); err != nil {
		t.Fatal(err)
	}
	ok := &AgentsConfig{Builtin: &BuiltinAgentsConfig{Small: BuiltinTierConfig{MCP: []string{"local"}}}}
	if err := validateAgentsConfig(ok, mcpCfg); err != nil {
		t.Fatalf("valid reference rejected: %v", err)
	}
	if got := BuiltinTierMCP(ok, "small"); len(got) != 1 || got[0] != "local" {
		t.Fatalf("BuiltinTierMCP = %v", got)
	}
	bad := &AgentsConfig{Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{MCP: []string{"missing"}}}}
	if err := validateAgentsConfig(bad, mcpCfg); err == nil || !strings.Contains(err.Error(), "undefined") {
		t.Fatalf("want undefined error, got %v", err)
	}
	if err := validateAgentsConfig(&AgentsConfig{Builtin: &BuiltinAgentsConfig{Small: BuiltinTierConfig{MCP: []string{"local", "local"}}}}, mcpCfg); err == nil || !strings.Contains(err.Error(), "duplicate") {
		t.Fatalf("want duplicate error, got %v", err)
	}
}

func TestConfigRejectsOmpMCPAndUnknownMCPField(t *testing.T) {
	dir := t.TempDir()
	cfg := `{"version":1,"nodeId":"node-1","nodeName":"n","listen":"127.0.0.1:7443","projects":[],"providerKeys":{},"agents":{"omp":{"small":{"mcp":["x"]}}}}`
	path := filepath.Join(dir, "config.json")
	if err := os.WriteFile(path, []byte(cfg), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadNodeConfig(dir); err == nil || !strings.Contains(err.Error(), "unknown field") {
		t.Fatalf("want unknown field error for agents.omp mcp, got %v", err)
	}
	cfg2 := `{"version":1,"nodeId":"node-1","nodeName":"n","listen":"127.0.0.1:7443","projects":[],"providerKeys":{},"mcp":{"servers":[{"id":"a","type":"stdio","command":"x","extra":1}]}}`
	if err := os.WriteFile(path, []byte(cfg2), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadNodeConfig(dir); err == nil || !strings.Contains(err.Error(), "unknown field") {
		t.Fatalf("want unknown field error for mcp server extra, got %v", err)
	}
}
