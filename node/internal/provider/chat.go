package provider

import (
	"fmt"
	"strings"
)

func wireContent(m Message) any {
	if len(m.Images) == 0 {
		return m.Content
	}
	parts := make([]map[string]any, 0, len(m.Images)+1)
	if m.Content != "" {
		parts = append(parts, map[string]any{"type": "text", "text": m.Content})
	}
	for _, img := range m.Images {
		parts = append(parts, map[string]any{
			"type": "image_url",
			"image_url": map[string]any{
				"url": "data:" + img.MimeType + ";base64," + img.Data,
			},
		})
	}
	return parts
}

// wireMessages converts logical context to the provider's Chat Completions
// message list. Local context metadata is never sent.
func wireMessages(messages []Message, compat Compat) ([]map[string]any, error) {
	if len(messages) == 0 {
		return nil, fmt.Errorf("model context is empty")
	}
	if messages[0].Role != "system" {
		return nil, fmt.Errorf("model context must start with a system message")
	}
	out := make([]map[string]any, 0, len(messages))
	for _, m := range messages {
		switch m.Role {
		case "system", "user":
			out = append(out, map[string]any{"role": m.Role, "content": wireContent(m)})
		case "assistant":
			wire := map[string]any{"role": "assistant"}
			content := m.Content
			if content == "" {
				if len(m.ToolCalls) > 0 {
					if compat.EmptyToolContent == nil {
						wire["content"] = nil
					} else {
						wire["content"] = *compat.EmptyToolContent
					}
				} else {
					wire["content"] = nil
				}
			} else {
				wire["content"] = content
			}
			// Both current thinking gateways require reasoning replay on assistant turns.
			wire["reasoning_content"] = m.ReasoningContent
			if len(m.ToolCalls) > 0 {
				calls := make([]map[string]any, 0, len(m.ToolCalls))
				for _, call := range m.ToolCalls {
					typ := call.Type
					if typ == "" {
						typ = "function"
					}
					calls = append(calls, map[string]any{
						"id":   call.ID,
						"type": typ,
						"function": map[string]any{
							"name":      call.Function.Name,
							"arguments": call.Function.Arguments,
						},
					})
				}
				wire["tool_calls"] = calls
			}
			out = append(out, wire)
		case "tool":
			out = append(out, map[string]any{
				"role":         "tool",
				"tool_call_id": m.ToolCallID,
				"content":      wireContent(m),
			})
		default:
			return nil, fmt.Errorf("unsupported model message role %q", m.Role)
		}
	}
	return out, nil
}

func availableToolsBlock(tools []Tool) string {
	manifest := make([]string, 0, len(tools))
	for _, tool := range tools {
		manifest = append(manifest, "- "+tool.Function.Name+": "+tool.Function.Description)
	}
	return fmt.Sprintf("\n\n<available_tools>\nThis is the complete, current tool list, generated from the tools attached to this request. Total tools: %d. When asked what tools or capabilities you have, answer from this list and use this total instead of recounting; ignore earlier claims about tool availability.\n%s\n</available_tools>",
		len(tools), strings.Join(manifest, "\n"))
}

func buildChatBody(spec Spec, req Request, effort string) (map[string]any, error) {
	messages, err := wireMessages(req.Messages, spec.Compat)
	if err != nil {
		return nil, err
	}
	if system := messages[0]; system["role"] == "system" {
		system["content"] = system["content"].(string) + availableToolsBlock(req.Tools)
	}
	body := map[string]any{
		"model":            spec.WireModel,
		"messages":         messages,
		"reasoning_effort": effort,
		"stream":           true,
		"stream_options":   map[string]any{"include_usage": true},
	}
	if len(req.Tools) > 0 {
		body["tools"] = req.Tools
		if spec.Compat.SupportsToolChoice {
			body["tool_choice"] = "auto"
		}
	}
	return body, nil
}
