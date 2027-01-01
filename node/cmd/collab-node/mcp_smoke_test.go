package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/store"
)

const fakeMCPStdioScript = `import json, sys
for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    req = json.loads(line)
    method = req.get("method")
    rid = req.get("id")
    if method == "notifications/initialized":
        continue
    if method == "initialize":
        out = {"jsonrpc": "2.0", "id": rid, "result": {
            "protocolVersion": req.get("params", {}).get("protocolVersion", "2025-06-18"),
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "fake-echo", "version": "1"}}}
    elif method == "tools/list":
        out = {"jsonrpc": "2.0", "id": rid, "result": {"tools": [{
            "name": "echo",
            "description": "Echo text",
            "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}}}]}}
    elif method == "tools/call":
        text = str(req.get("params", {}).get("arguments", {}).get("text", ""))
        out = {"jsonrpc": "2.0", "id": rid, "result": {"content": [{"type": "text", "text": "echo:" + text}]}}
    else:
        out = {"jsonrpc": "2.0", "id": rid, "error": {"code": -32601, "message": "method not found"}}
    sys.stdout.write(json.dumps(out) + "\n")
    sys.stdout.flush()
`

func TestSingleBinaryMCPFakeStdioInitializeAndToolsList(t *testing.T) {
	if testing.Short() {
		t.Skip("binary smoke skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	base := t.TempDir()
	project := writeTestProject(t, base)
	script := filepath.Join(base, "fake_mcp.py")
	if err := os.WriteFile(script, []byte(fakeMCPStdioScript), 0o600); err != nil {
		t.Fatal(err)
	}
	dataDir := filepath.Join(base, "data")
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	listen := fmt.Sprintf("127.0.0.1:%d", freeTCPPort(t, "127.0.0.1"))
	timeoutMs := 5000
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: idgen.UUID(), NodeName: "mcp fake node",
		Listen: listen, Projects: []config.ProjectConfig{{ID: "demo", Root: project}},
		ProviderKeys: map[string]string{"opencode-go": "fake-opencode-key", "kimi-code": "fake-kimi-key"},
		MCP: &config.MCPConfig{Servers: []config.MCPServerConfig{{
			ID: "fake", Type: "stdio", Command: "python3", Args: []string{"-u", script}, TimeoutMs: &timeoutMs,
		}}},
		Agents: &config.AgentsConfig{Builtin: &config.BuiltinAgentsConfig{
			Good: config.BuiltinTierConfig{MCP: []string{"fake"}},
		}},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatalf("validate config: %v", err)
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	cmd, logs, waitCh := startNodeProcess(t, nodeBin, "serve", "-dataDir", dataDir)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})
	waitHTTPReady(t, "http://"+listen+"/healthz", 15*time.Second)

	pairOut, err := store.GeneratePairing(dataDir)
	if err != nil {
		t.Fatalf("GeneratePairing: %v", err)
	}
	payload, key := decodePairingPayload(t, pairOut)
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	lan := dialNode(t, ctx, payload.Endpoints[0].URL, cfg.NodeID, key)
	pairRes := channelRequest(t, ctx, lan, "POST", "/v1/pair", map[string]any{
		"nodeId": cfg.NodeID, "code": pairOut.Code, "deviceName": "mcp test phone",
	}, "")
	if pairRes.status != 200 {
		t.Fatalf("pair status=%d body=%s", pairRes.status, pairRes.body)
	}
	paired := decodeJSON[struct {
		DeviceToken string `json:"deviceToken"`
	}](t, pairRes.body)
	createRes := channelRequest(t, ctx, lan, "POST", "/v1/workers", map[string]any{
		"requestId": "mcp-worker-1", "projectId": "demo", "profileId": "good", "title": "MCP check", "brief": "mcp fake check",
	}, paired.DeviceToken)
	if createRes.status != 201 {
		t.Fatalf("create worker = %d %s", createRes.status, createRes.body)
	}

	deadline := time.Now().Add(10 * time.Second)
	found := false
	for time.Now().Before(deadline) {
		if logFilesContain(t, filepath.Join(dataDir, "logs"), "server fake connected (1 tools)") {
			found = true
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if !found {
		t.Fatalf("node logs did not show MCP initialize+tools/list success; logs=%s", logs.String())
	}
	_ = cmd.Process.Signal(syscall.SIGTERM)
	select {
	case <-waitCh:
	case <-time.After(10 * time.Second):
		t.Fatal("node did not stop after SIGTERM")
	}
	stopped = true
}

func logFilesContain(t *testing.T, dir, needle string) bool {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return false
	}
	for _, e := range entries {
		if !strings.HasSuffix(e.Name(), ".jsonl") {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(dir, e.Name()))
		if err == nil && strings.Contains(string(raw), needle) {
			return true
		}
	}
	return false
}
