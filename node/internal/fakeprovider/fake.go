// Package fakeprovider is a deterministic test-only provider.Streamer. It is
// never imported by the production collab-node build.
package fakeprovider

import (
	"context"
	"encoding/json"
	"errors"
	"strings"

	"collab/node/internal/provider"
)

// Fake scripts responses from the Worker brief's test markers.
type Fake struct{}

// New constructs the deterministic fake streamer.
func New() *Fake { return &Fake{} }

func initialBrief(req provider.Request) string {
	for _, m := range req.Messages {
		if m.Role == "user" {
			return m.Content
		}
	}
	return ""
}

func lastUser(req provider.Request) (string, bool) {
	for idx := len(req.Messages) - 1; idx >= 0; idx-- {
		m := req.Messages[idx]
		if m.Role == "user" {
			return m.Content, true
		}
	}
	return "", false
}

func hasToolResult(req provider.Request, id string) bool {
	for _, m := range req.Messages {
		if m.Role == "tool" && m.ToolCallID == id {
			return true
		}
	}
	return false
}

func call(id, name string, args any) provider.ToolCall {
	raw, _ := json.Marshal(args)
	return provider.ToolCall{
		ID:   id,
		Type: "function",
		Function: provider.ToolCallFunction{
			Name:      name,
			Arguments: string(raw),
		},
	}
}

// Stream implements provider.Streamer.
func (f *Fake) Stream(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
	brief := initialBrief(req)
	usage := provider.Usage{Reported: true, PromptTokens: 100, CompletionTokens: 10, CacheHitTokens: 20}
	generationMs := int64(500)

	if strings.Contains(brief, "WAIT_ABORT") {
		<-ctx.Done()
		return provider.Result{}, ctx.Err()
	}
	if strings.Contains(brief, "FAIL") {
		return provider.Result{}, errors.New("fake provider failure")
	}
	if strings.Contains(brief, "NO_USAGE") {
		usage = provider.Usage{}
	}
	if strings.Contains(brief, "NO_TIMING") {
		generationMs = 0
	}
	if onOutput != nil {
		onOutput()
	}
	stop := func(text string) (provider.Result, error) {
		return provider.Result{
			Message:      provider.Message{Role: "assistant", Content: text, ReasoningContent: "fake reasoning"},
			Usage:        usage,
			GenerationMs: generationMs,
			FinishReason: "stop",
		}, nil
	}
	tool := func(c provider.ToolCall) (provider.Result, error) {
		return provider.Result{
			Message:      provider.Message{Role: "assistant", ReasoningContent: "fake reasoning", ToolCalls: []provider.ToolCall{c}},
			Usage:        usage,
			GenerationMs: generationMs,
			FinishReason: "tool_calls",
		}, nil
	}

	if strings.Contains(brief, "WAIT_STEER") {
		if last, ok := lastUser(req); ok && last != brief {
			return stop("done: " + last)
		}
		// Keep the Worker running long enough for API/emulator test clients to
		// accept a steer during an active tool; steer must not cancel this
		// command, so the next round sees the injected user message.
		return tool(call("call-steer-wait", "bash", map[string]any{"command": "sleep 4"}))
	}
	if strings.Contains(brief, "DEFER_SETTLE") {
		return stop("deferred result")
	}
	if idx := strings.Index(brief, "WRITE:"); idx >= 0 {
		fields := strings.Fields(brief[idx+len("WRITE:"):])
		if len(fields) > 0 {
			callID := "call-write-" + fields[0]
			if !hasToolResult(req, callID) {
				return tool(call(callID, "write", map[string]any{
					"path": fields[0], "content": "written by deterministic fake provider\n",
				}))
			}
		}
	}
	return stop("Result for: " + brief)
}
