package mcp

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
)

// RawTool is one validated, redacted MCP tool exposed by a connected server.
type RawTool struct {
	Name        string
	Description string
	InputSchema map[string]any
}

// ServerCatalog is the validated tool list for one server.
type ServerCatalog struct {
	ID    string
	Tools []RawTool
}

// Catalog is the combined result of ensuring all allowlisted servers.
type Catalog struct {
	ConfigHash string
	Servers    []ServerCatalog
}

// CallResult is model-visible text from one MCP tools/call. IsError mirrors the
// server's isError field; it never fails the Worker.
type CallResult struct {
	Content string
	IsError bool
}

func listServerTools(ctx context.Context, tr transport, serverID string, redactor *Redactor, logf func(level, source, message string)) ([]RawTool, error) {
	tools := make([]RawTool, 0)
	total := 0
	totalBytes := 0
	cursor := ""
	for pages := 1; ; pages++ {
		if pages > maxToolsListPages {
			return nil, errors.New("tools/list exceeded page limit")
		}
		params := map[string]any{}
		if cursor != "" {
			params["cursor"] = cursor
		}
		raw, err := tr.Call(ctx, "tools/list", params)
		if err != nil {
			return nil, err
		}
		totalBytes += len(raw)
		if totalBytes > maxToolsListBytes {
			return nil, errors.New("tools/list exceeded size limit")
		}
		var res struct {
			Tools      []json.RawMessage `json:"tools"`
			NextCursor *string           `json:"nextCursor"`
		}
		if err := json.Unmarshal(raw, &res); err != nil {
			return nil, errors.New("invalid tools/list result")
		}
		total += len(res.Tools)
		if total > maxServerTools {
			return nil, errors.New("tools/list exceeded tool limit")
		}
		for _, item := range res.Tools {
			if tool, ok := parseListedTool(item, serverID, redactor, logf); ok {
				tools = append(tools, tool)
			}
		}
		if res.NextCursor == nil || *res.NextCursor == "" {
			break
		}
		cursor = *res.NextCursor
	}
	return tools, nil
}

func parseListedTool(raw json.RawMessage, serverID string, redactor *Redactor, logf func(level, source, message string)) (RawTool, bool) {
	drop := func(name, reason string) {
		if logf != nil {
			logf("warning", "mcp", fmt.Sprintf("tool skipped server=%s tool=%q reason=%s", serverID, safeDiagnosticName(name, redactor), reason))
		}
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(raw, &fields); err != nil || fields == nil {
		drop("", "invalid tool object")
		return RawTool{}, false
	}
	nameRaw, ok := fields["name"]
	if !ok {
		drop("", "missing name")
		return RawTool{}, false
	}
	var name string
	if err := json.Unmarshal(nameRaw, &name); err != nil {
		drop("", "name is not a string")
		return RawTool{}, false
	}
	if strings.TrimSpace(name) == "" {
		drop(name, "missing name")
		return RawTool{}, false
	}
	description := ""
	if descRaw, ok := fields["description"]; ok && string(trimSpaceBytes(descRaw)) != "null" {
		if err := json.Unmarshal(descRaw, &description); err != nil {
			drop(name, "description is not a string")
			return RawTool{}, false
		}
		if len(description) > maxToolDescription {
			drop(name, "description too long")
			return RawTool{}, false
		}
		description = redactor.Apply(description)
		if len(description) > maxToolDescription {
			description = truncateMarked(description, maxToolDescription)
		}
	}
	schema := map[string]any{}
	if schemaRaw, ok := fields["inputSchema"]; ok {
		trimmed := trimSpaceBytes(schemaRaw)
		if len(trimmed) > 0 && string(trimmed) != "null" {
			if len(trimmed) > maxToolSchemaBytes {
				drop(name, "inputSchema too large")
				return RawTool{}, false
			}
			if trimmed[0] == '{' {
				var parsed map[string]any
				if err := json.Unmarshal(trimmed, &parsed); err != nil || parsed == nil {
					drop(name, "inputSchema is invalid")
					return RawTool{}, false
				}
				redacted, _ := redactJSONValue(parsed, redactor).(map[string]any)
				if redacted != nil {
					schema = redacted
				}
			}
		}
	}
	return RawTool{Name: name, Description: description, InputSchema: schema}, true
}

func redactJSONValue(v any, redactor *Redactor) any {
	switch val := v.(type) {
	case string:
		return redactor.Apply(val)
	case map[string]any:
		out := make(map[string]any, len(val))
		for k, item := range val {
			out[k] = redactJSONValue(item, redactor)
		}
		return out
	case []any:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = redactJSONValue(item, redactor)
		}
		return out
	default:
		return v
	}
}

func parseCallToolResult(raw json.RawMessage, redactor *Redactor) (CallResult, error) {
	var obj struct {
		Content []json.RawMessage `json:"content"`
		IsError bool              `json:"isError"`
	}
	if err := json.Unmarshal(raw, &obj); err != nil {
		return CallResult{}, errors.New("invalid MCP tool result")
	}
	parts := make([]string, 0, len(obj.Content))
	for _, item := range obj.Content {
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(item, &fields); err != nil || fields == nil {
			parts = append(parts, "[unsupported MCP content: unknown]")
			continue
		}
		typ := ""
		if typeRaw, ok := fields["type"]; ok {
			_ = json.Unmarshal(typeRaw, &typ)
		}
		if typ != "text" {
			if typ == "" {
				typ = "unknown"
			}
			parts = append(parts, "[unsupported MCP content: "+safeContentType(typ, redactor)+"]")
			continue
		}
		textRaw, ok := fields["text"]
		var text string
		if !ok || json.Unmarshal(textRaw, &text) != nil {
			parts = append(parts, "[unsupported MCP content: text]")
			continue
		}
		parts = append(parts, text)
	}
	text := redactor.Apply(strings.Join(parts, "\n"))
	limit := maxResultTextBytes
	if obj.IsError {
		limit = maxErrorTextBytes
		if text == "" {
			text = "MCP tool returned an error"
		}
	}
	return CallResult{Content: truncateMarked(text, limit), IsError: obj.IsError}, nil
}

func modelErrorResult(redactor *Redactor, err error) CallResult {
	msg := "MCP error"
	if err != nil {
		msg = redactor.Apply(err.Error())
	}
	return CallResult{Content: truncateMarked(msg, maxErrorTextBytes), IsError: true}
}

func safeDiagnosticName(name string, redactor *Redactor) string {
	s := strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' || r < 0x20 || r == 0x7f {
			return ' '
		}
		return r
	}, name)
	if redactor != nil {
		s = redactor.Apply(s)
	}
	return truncateMarked(s, 80)
}

func safeContentType(typ string, redactor *Redactor) string {
	typ = strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' || r < 0x20 || r == 0x7f || r == ']' {
			return ' '
		}
		return r
	}, typ)
	if redactor != nil {
		typ = redactor.Apply(typ)
	}
	return truncateMarked(typ, 64)
}
