package agent

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/mcp"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func TestAgentMCPHelperProcess(t *testing.T) {
	if os.Getenv("GO_WANT_AGENT_MCP_HELPER") != "1" {
		return
	}
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64<<10), 1<<20)
	enc := json.NewEncoder(os.Stdout)
	for scanner.Scan() {
		var req struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
		}
		if err := json.Unmarshal(scanner.Bytes(), &req); err != nil {
			continue
		}
		if req.Method == "notifications/initialized" {
			continue
		}
		var result any
		switch req.Method {
		case "initialize":
			result = map[string]any{"protocolVersion": "2025-06-18", "capabilities": map[string]any{}, "serverInfo": map[string]any{"name": "fake", "version": "1"}}
		case "tools/list":
			result = map[string]any{"tools": []any{map[string]any{
				"name": "Echo", "description": "echo tool",
				"inputSchema": map[string]any{"type": "object", "properties": map[string]any{"text": map[string]any{"type": "string"}}},
			}}}
		case "tools/call":
			result = map[string]any{"content": []any{map[string]any{"type": "text", "text": "echo:hello"}}}
		default:
			_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": req.ID, "error": map[string]any{"code": -32601, "message": "not found"}})
			continue
		}
		_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": req.ID, "result": result})
	}
	os.Exit(0)
}

func TestAgentSkillsAndMCPRoundTrip(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	base := t.TempDir()
	root := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(root, ".agents", "skills", "demo"), 0o755); err != nil {
		t.Fatal(err)
	}
	skillBody := "---\nname: demo\ndescription: Demo skill for the worker\n---\n# Demo Skill\n"
	if err := os.WriteFile(filepath.Join(root, ".agents", "skills", "demo", "SKILL.md"), []byte(skillBody), 0o644); err != nil {
		t.Fatal(err)
	}
	dataDir := filepath.Join(base, "data")
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	timeoutMs := 5000
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: "agent-mcp-node", NodeName: "agent mcp test",
		Listen: "127.0.0.1:7443", Projects: []config.ProjectConfig{{ID: "proj", Root: root}},
		ProviderKeys: map[string]string{"opencode-go": "fake"},
		MCP: &config.MCPConfig{Servers: []config.MCPServerConfig{{
			ID: "fake", Type: "stdio", Command: os.Args[0],
			Args:      []string{"-test.run=^TestAgentMCPHelperProcess$"},
			Env:       map[string]string{"GO_WANT_AGENT_MCP_HELPER": "1"},
			TimeoutMs: &timeoutMs,
		}}},
		Agents: &config.AgentsConfig{Builtin: &config.BuiltinAgentsConfig{
			Good: config.BuiltinTierConfig{MCP: []string{"fake"}},
		}},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	rawCfg, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(rawCfg, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{Name: "agent mcp test", Limits: config.DefaultLimits(), Agents: cfg.Agents}
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "worker-mcp", ProjectID: "proj", ProfileID: "good", ProfileRevision: 2,
			Name: "Worker", Title: "Skills MCP task", ModelAlias: "ds", ModelName: "DeepSeek", Effort: "high",
			Brief: "run skills and mcp", Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: root, ProfileName: "Good Worker",
		ProfilePrompt: "Be exact.", SessionID: "session-mcp",
		Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
	}
	if err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		mu.Lock()
		requests = append(requests, req)
		call := len(requests)
		mu.Unlock()
		if onOutput != nil {
			onOutput()
		}
		switch call {
		case 1:
			foundMCP := false
			for _, tool := range req.Tools {
				if tool.Function.Name == "mcp__fake_echo" {
					foundMCP = true
				}
			}
			if !foundMCP {
				return provider.Result{}, fmt.Errorf("MCP tool missing from request tools")
			}
			return toolResult("call-skill", "read", map[string]any{"path": "skill://demo"}, "tool_calls"), nil
		case 2:
			if !strings.Contains(req.Messages[len(req.Messages)-1].Content, "# Demo Skill") {
				return provider.Result{}, fmt.Errorf("skill content missing from tool result")
			}
			return toolResult("call-mcp", "mcp__fake_echo", map[string]any{"text": "hello"}, "tool_calls"), nil
		case 3:
			if req.Messages[len(req.Messages)-1].Content != "echo:hello" {
				return provider.Result{}, fmt.Errorf("MCP result = %q", req.Messages[len(req.Messages)-1].Content)
			}
			return finalResult("done", "stop"), nil
		default:
			return provider.Result{}, fmt.Errorf("unexpected round %d", call)
		}
	})
	sup := NewSupervisor(st, streamer, func() config.Settings { return settings }, nil)
	mgr := mcp.New(cfg.MCP, st.CanonicalDataDir(), nil)
	sup.SetMCPManager(mgr)
	t.Cleanup(func() {
		sup.Shutdown()
		mgr.Shutdown()
		_ = st.Close()
	})
	sup.Start(rec.ID)
	deadline := time.Now().Add(8 * time.Second)
	var final model.Worker
	for time.Now().Before(deadline) {
		current, err := st.GetWorker(rec.ID)
		if err != nil {
			t.Fatal(err)
		}
		final = current.Worker
		if final.Status == "idle" {
			break
		}
		if final.Status == "failed" || final.Status == "interrupted" || final.Status == "cancelled" {
			t.Fatalf("worker ended %s: %s", final.Status, final.Error)
		}
		time.Sleep(10 * time.Millisecond)
	}
	if final.Status != "idle" || final.Result != "done" {
		t.Fatalf("final worker = %+v", final)
	}
	stored, err := st.GetWorker(rec.ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(stored.Skills) != 1 || stored.Skills[0].Name != "demo" || stored.Skills[0].SHA256 == "" {
		t.Fatalf("skills snapshot not persisted: %+v", stored.Skills)
	}
	if stored.MCP == nil || stored.MCP.ConfigHash == "" || stored.MCP.ToolsHash == "" {
		t.Fatalf("MCP snapshot not persisted: %+v", stored.MCP)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 3 {
		t.Fatalf("want 3 rounds, got %d", len(requests))
	}
	system := requests[0].Messages[0].Content
	if !strings.Contains(system, "## Available skills") || !strings.Contains(system, "- demo: Demo skill for the worker") {
		t.Fatalf("skills catalog missing from system prompt: %q", system)
	}
	if strings.Contains(system, "mcp__fake_echo") {
		t.Fatalf("MCP tools must not be in persisted system prompt: %q", system)
	}
}
