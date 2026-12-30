package agent

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const (
	fakeOmpUIID = "ui-1"
	ompResult   = "omp finished: src/main.go, src/new.go"
)

type fakeOmpInvocation struct {
	Args       []string `json:"args"`
	Env        []string `json:"env"`
	SessionID  string   `json:"sessionId"`
	SessionDir string   `json:"sessionDir"`
	Cwd        string   `json:"cwd"`
}

func TestOmpHelperProcess(t *testing.T) {
	if os.Getenv("GO_WANT_HELPER_PROCESS") != "1" {
		return
	}
	os.Exit(runFakeOmp())
}

func runFakeOmp() int {
	args := os.Args
	start := -1
	for i, arg := range args {
		if arg == "--" {
			start = i + 1
			break
		}
	}
	if start < 0 || start >= len(args) {
		fmt.Fprintln(os.Stderr, "fake omp: missing args after --")
		return 2
	}
	ompArgs := args[start:]
	inv := fakeOmpInvocation{Args: ompArgs, Env: os.Environ()}
	for i, arg := range ompArgs {
		switch arg {
		case "--cwd", "--session-id", "--session-dir":
			if i+1 < len(ompArgs) {
				switch arg {
				case "--cwd":
					inv.Cwd = ompArgs[i+1]
				case "--session-id":
					inv.SessionID = ompArgs[i+1]
				case "--session-dir":
					inv.SessionDir = ompArgs[i+1]
				}
			}
		}
	}
	if inv.SessionDir != "" {
		raw, _ := json.Marshal(inv)
		name := "invocation-" + inv.SessionID + ".json"
		if err := os.WriteFile(filepath.Join(inv.SessionDir, name), raw, 0o600); err != nil {
			fmt.Fprintln(os.Stderr, "fake omp: write invocation:", err)
			return 2
		}
	}
	h := &fakeOmp{inv: inv}
	h.writeFrame(map[string]any{
		"type": "ready", "protocolVersion": 1, "supportedProtocolVersions": []int{1, 2},
		"maxFrameBytes": 1048576, "maxReassembledFrameBytes": 67108864,
		"supportsBashExcludeFromContext": true,
	})
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 1<<20)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var cmd struct {
			ID              string `json:"id"`
			Type            string `json:"type"`
			Message         string `json:"message"`
			ProtocolVersion int    `json:"protocolVersion"`
			Cancelled       bool   `json:"cancelled"`
		}
		if err := json.Unmarshal([]byte(line), &cmd); err != nil {
			h.writeFrame(map[string]any{"type": "response", "command": "parse", "success": false, "error": err.Error()})
			continue
		}
		h.handleCommand(cmd)
	}
	return 0
}

type fakeOmp struct {
	inv fakeOmpInvocation

	promptID      string
	scenario      string
	turns         int
	awaitingUI    bool
	awaitingSteer bool
	settledFirst  bool
	lastResult    string
}

func (h *fakeOmp) writeFrame(v any) {
	raw, err := json.Marshal(v)
	if err != nil {
		return
	}
	raw = append(raw, '\n')
	_, _ = os.Stdout.Write(raw)
}

func (h *fakeOmp) respond(id, command string, data any) {
	frame := map[string]any{"id": id, "type": "response", "command": command, "success": true}
	if data != nil {
		frame["data"] = data
	}
	h.writeFrame(frame)
}

func (h *fakeOmp) fail(id, command, message string) {
	h.writeFrame(map[string]any{"id": id, "type": "response", "command": command, "success": false, "error": message})
}

func (h *fakeOmp) marker(name, content string) {
	if h.inv.Cwd == "" {
		return
	}
	_ = os.WriteFile(filepath.Join(h.inv.Cwd, name), []byte(content), 0o600)
}

func (h *fakeOmp) handleCommand(cmd struct {
	ID              string `json:"id"`
	Type            string `json:"type"`
	Message         string `json:"message"`
	ProtocolVersion int    `json:"protocolVersion"`
	Cancelled       bool   `json:"cancelled"`
}) {
	switch cmd.Type {
	case "negotiate_protocol":
		h.respond(cmd.ID, "negotiate_protocol", map[string]any{"protocolVersion": cmd.ProtocolVersion})
	case "get_state":
		h.respond(cmd.ID, "get_state", map[string]any{
			"sessionId":    h.inv.SessionID,
			"isSettled":    true,
			"model":        map[string]any{"provider": "fake", "id": "fake-model", "contextWindow": 1048576},
			"contextUsage": map[string]any{"tokens": 777, "contextWindow": 1048576, "percent": 0.074},
		})
	case "get_last_assistant_text":
		text := h.lastResult
		if h.scenario == "SETTLED_STEER" && !h.settledFirst {
			h.marker("omp-awaiting-get-last", "waiting")
			time.Sleep(300 * time.Millisecond)
			h.settledFirst = true
			text = "first turn result"
		}
		h.respond(cmd.ID, "get_last_assistant_text", map[string]any{"text": text})
	case "extension_ui_response":
		if cmd.ID == fakeOmpUIID && cmd.Cancelled {
			h.marker("omp-ui-denied", "cancelled")
		}
		if h.awaitingUI {
			h.awaitingUI = false
			h.emitAfterUI()
		}
	case "prompt":
		h.startPrompt(cmd.ID, cmd.Message)
	case "steer", "follow_up":
		h.respond(cmd.ID, cmd.Type, nil)
		if h.awaitingSteer {
			h.awaitingSteer = false
			h.marker("omp-steer-received", cmd.Message)
			h.emitAssistantEnd()
			h.writeFrame(map[string]any{
				"type": "prompt_result", "id": h.promptID, "agentInvoked": true,
				"status": "completed", "sessionSettled": true,
			})
			h.writeFrame(map[string]any{"type": "session_settled"})
		}
	case "abort":
		h.respond(cmd.ID, "abort", nil)
		if h.promptID != "" {
			h.writeFrame(map[string]any{"type": "agent_end", "messages": []any{}, "isTerminal": true, "yielded": true})
			h.writeFrame(map[string]any{
				"type": "prompt_result", "id": h.promptID, "agentInvoked": true,
				"status": "aborted", "sessionSettled": true,
			})
			h.writeFrame(map[string]any{"type": "session_settled"})
			h.promptID = ""
			h.awaitingSteer = false
		}
	default:
		h.fail(cmd.ID, cmd.Type, "unsupported command")
	}
}

func (h *fakeOmp) startPrompt(id, message string) {
	prevScenario := h.scenario
	h.promptID = id
	h.turns++
	h.scenario = "NORMAL"
	for _, marker := range []string{"WAIT_STEER", "WAIT_ABORT", "HOLD", "ERROR", "CRASH", "SETTLED_STEER"} {
		if strings.Contains(message, marker) {
			h.scenario = marker
			break
		}
	}
	if h.turns > 1 && prevScenario == "SETTLED_STEER" {
		h.scenario = "SETTLED_STEER"
	}
	h.respond(id, "prompt", map[string]any{"agentInvoked": true})
	h.writeFrame(map[string]any{"type": "agent_start"})
	h.writeFrame(map[string]any{
		"type": "message_update", "messageId": "m1",
		"message":               map[string]any{"role": "assistant", "content": []any{}},
		"assistantMessageEvent": map[string]any{"type": "text_delta", "contentIndex": 0, "delta": "working"},
	})
	switch h.scenario {
	case "CRASH":
		os.Exit(7)
	case "ERROR":
		h.emitAssistantEnd()
		h.writeFrame(map[string]any{"type": "agent_end", "messages": []any{}, "isTerminal": true, "yielded": true})
		h.writeFrame(map[string]any{
			"type": "prompt_result", "id": id, "agentInvoked": true, "status": "error",
			"error": map[string]any{
				"message":  "fake provider failed with key sk-secret-token-9999",
				"provider": "fake", "model": "fake-model", "retryable": false,
			},
		})
		h.writeFrame(map[string]any{"type": "session_settled"})
	case "WAIT_STEER":
		h.awaitingSteer = true
		h.lastResult = "omp after steer"
	case "WAIT_ABORT", "HOLD":
		// Stay live until abort/termination.
	case "SETTLED_STEER":
		if h.turns == 1 {
			h.lastResult = "first turn result"
			h.emitAssistantEnd()
			h.writeFrame(map[string]any{"type": "agent_end", "messages": []any{}, "isTerminal": true, "yielded": true})
			h.writeFrame(map[string]any{
				"type": "prompt_result", "id": id, "agentInvoked": true,
				"status": "completed", "sessionSettled": true,
			})
			h.writeFrame(map[string]any{"type": "session_settled"})
		} else {
			h.lastResult = "second turn result"
			h.emitAssistantEnd()
			h.writeFrame(map[string]any{"type": "agent_end", "messages": []any{}, "isTerminal": true, "yielded": true})
			h.writeFrame(map[string]any{
				"type": "prompt_result", "id": id, "agentInvoked": true,
				"status": "completed", "sessionSettled": true,
			})
			h.writeFrame(map[string]any{"type": "session_settled"})
		}
	default:
		h.lastResult = ompResult
		h.writeFrame(map[string]any{
			"type": "tool_execution_start", "toolCallId": "tc1", "toolName": "edit",
			"args": map[string]any{"path": "src/main.go"},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_end", "toolCallId": "tc1", "toolName": "edit",
			"result": map[string]any{"content": []any{map[string]any{"type": "text", "text": "ok"}}},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_start", "toolCallId": "tc2", "toolName": "bash",
			"args": map[string]any{"command": "go test ./..."},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_end", "toolCallId": "tc2", "toolName": "bash",
			"result": map[string]any{
				"content": []any{map[string]any{"type": "text", "text": "Command exited with code 0."}},
				"details": map[string]any{"exitCode": 0},
			},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_start", "toolCallId": "tc3", "toolName": "write",
			"args": map[string]any{"path": "src/new.go"},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_end", "toolCallId": "tc3", "toolName": "write",
			"result": map[string]any{"content": []any{map[string]any{"type": "text", "text": "ok"}}},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_start", "toolCallId": "tc4", "toolName": "edit",
			"args": map[string]any{"path": "src/main.go"},
		})
		h.writeFrame(map[string]any{
			"type": "tool_execution_end", "toolCallId": "tc4", "toolName": "edit",
			"result": map[string]any{"content": []any{map[string]any{"type": "text", "text": "ok"}}},
		})
		h.writeFrame(map[string]any{"type": "auto_compaction_start", "reason": "threshold", "action": "compact"})
		h.writeFrame(map[string]any{"type": "auto_compaction_end", "aborted": false})
		h.emitAssistantEnd()
		h.writeFrame(map[string]any{
			"type": "extension_ui_request", "id": fakeOmpUIID, "method": "confirm",
			"title": "Allow tool? sk-secret-title-123", "message": "confirm?",
		})
		h.awaitingUI = true
		_, _ = os.Stderr.WriteString("stderr diagnostic: fake omp run failed sk-secret-stderr-55555\n")
	}
}

func (h *fakeOmp) emitAssistantEnd() {
	h.writeFrame(map[string]any{
		"type": "message_end", "messageId": "m1",
		"message": map[string]any{
			"role":    "assistant",
			"content": []any{map[string]any{"type": "text", "text": h.lastResult}},
			"usage": map[string]any{
				"input": 120, "output": 12, "cacheRead": 30, "cacheWrite": 0,
				"totalTokens": 162, "cost": map[string]any{"input": 0, "output": 0, "cacheRead": 0, "cacheWrite": 0, "total": 0},
			},
			"stopReason": "stop",
			"timestamp":  time.Now().Add(-700 * time.Millisecond).UnixMilli(),
		},
	})
}

func (h *fakeOmp) emitAfterUI() {
	h.writeFrame(map[string]any{"type": "agent_end", "messages": []any{}, "isTerminal": true, "yielded": true})
	h.writeFrame(map[string]any{
		"type": "prompt_result", "id": h.promptID, "agentInvoked": true,
		"status": "completed", "sessionSettled": true,
	})
	h.writeFrame(map[string]any{"type": "session_settled"})
}
