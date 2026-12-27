package agent

import (
	"encoding/json"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"

	"collab/node/internal/config"
	"collab/node/internal/provider"
)

const (
	recentCharLimit    = 20_000
	minCompactionChars = 20_000
	maxDigestChars     = 12_000
)

const baseSystemPrompt = `You are a coding Worker running on a managed project on a Collab Agent Node.

Work directly in the project using the provided tools. Inspect relevant files before editing, implement root-cause fixes, keep changes coherent, and verify your work. All file tool paths are relative to the project root. The bash tool runs with the project root as its working directory, but it is not sandboxed: it can access the host user's files and the network.

Do not expose credentials or private data. Do not commit or push unless the user explicitly asks. Finish with a concise report of the actual changes, commands run, and observed results.`

// modelContext is the single Worker's live model transcript. It is not a
// public API object and is never shared between Workers.
type modelContext struct {
	Messages         []provider.Message
	LastPromptTokens int
}

func newModelContext(profilePrompt, brief, projectInstructions string) *modelContext {
	system := baseSystemPrompt
	if strings.TrimSpace(profilePrompt) != "" {
		system += "\n\n## Worker profile prompt\n\n" + profilePrompt
	}
	if strings.TrimSpace(projectInstructions) != "" {
		system += "\n\n" + projectInstructions
	}
	return &modelContext{Messages: []provider.Message{
		{Role: "system", Content: system},
		{Role: "user", Content: brief},
	}}
}

func (c *modelContext) addAssistant(result provider.Result) {
	c.Messages = append(c.Messages, result.Message)
	if result.Usage.Reported {
		c.LastPromptTokens = result.Usage.PromptTokens
	}
}

func (c *modelContext) addToolResult(callID, name, content string) {
	c.Messages = append(c.Messages, provider.Message{
		Role:       "tool",
		ToolCallID: callID,
		Content:    content,
	})
}

func (c *modelContext) addUser(content string) {
	c.Messages = append(c.Messages, provider.Message{Role: "user", Content: content})
}

func approxTokensChars(chars int) int {
	if chars <= 0 {
		return 0
	}
	return (chars + 2) / 3
}

// EstimateTokens is a deliberately conservative size estimate when no usage
// block has been reported yet. Reported prompt usage is used when larger.
func (c *modelContext) EstimateTokens(tools []provider.Tool) int {
	chars := 0
	for _, m := range c.Messages {
		chars += len(m.Role) + len(m.Content) + len(m.ReasoningContent) + len(m.ToolCallID) + 32
		for _, call := range m.ToolCalls {
			chars += len(call.ID) + len(call.Function.Name) + len(call.Function.Arguments) + 16
		}
	}
	for _, tool := range tools {
		if raw, err := json.Marshal(tool); err == nil {
			chars += len(raw)
		}
	}
	est := approxTokensChars(chars)
	if c.LastPromptTokens > est {
		return c.LastPromptTokens
	}
	return est
}

func messageChars(m provider.Message) int {
	chars := len(m.Role) + len(m.Content) + len(m.ReasoningContent) + len(m.ToolCallID) + 32
	for _, call := range m.ToolCalls {
		chars += len(call.ID) + len(call.Function.Name) + len(call.Function.Arguments) + 16
	}
	return chars
}

func contextChars(messages []provider.Message) int {
	total := 0
	for _, m := range messages {
		total += messageChars(m)
	}
	return total
}

const (
	compactionNote = "[Context compacted]"
	digestOpen     = "<context-digest>\n"
	digestClose    = "</context-digest>"
)

func priorDigest(message string) string {
	if !strings.HasPrefix(message, compactionNote) {
		return ""
	}
	start := strings.Index(message, digestOpen)
	end := strings.LastIndex(message, digestClose)
	if start < 0 || end < start+len(digestOpen) {
		return ""
	}
	return message[start+len(digestOpen) : end]
}

func dialogueDigest(messages []provider.Message) string {
	blocks := make([]string, 0)
	for _, m := range messages {
		switch m.Role {
		case "user":
			if strings.HasPrefix(strings.TrimSpace(m.Content), compactionNote) {
				if d := strings.TrimSpace(priorDigest(m.Content)); d != "" {
					blocks = append(blocks, d)
				}
				continue
			}
			if strings.TrimSpace(m.Content) != "" {
				blocks = append(blocks, "[user]\n"+m.Content)
			}
		case "assistant":
			if strings.TrimSpace(m.Content) != "" {
				blocks = append(blocks, "[assistant]\n"+m.Content)
			}
		}
	}
	digest := strings.Join(blocks, "\n\n")
	if len(digest) <= maxDigestChars {
		return digest
	}
	head := maxDigestChars / 3
	tail := maxDigestChars - head
	cutHead := head
	for cutHead > 0 && !utf8.RuneStart(digest[cutHead]) {
		cutHead--
	}
	cutTail := len(digest) - tail
	for cutTail < len(digest) && !utf8.RuneStart(digest[cutTail]) {
		cutTail++
	}
	elided := cutTail - cutHead
	return digest[:cutHead] + "\n\n[… " + strconv.Itoa(elided) + " digest chars elided …]\n\n" + digest[cutTail:]
}

func compactionMessage(digest string) string {
	return compactionNote + " Earlier conversation was summarized below; tool calls and results before this note are no longer available. Re-inspect project files if details are needed.\n\n" +
		digestOpen + digest + digestClose
}

// findCompactionCut returns the first kept message index. Earlier messages
// [1, cut) are archived. A cut never begins inside a tool-result batch.
func findCompactionCut(messages []provider.Message) int {
	if len(messages) <= 2 {
		return 1
	}
	cut := len(messages) - 1
	kept := 0
	for cut > 1 && kept < recentCharLimit {
		kept += messageChars(messages[cut])
		if kept >= recentCharLimit {
			break
		}
		cut--
	}
	for cut > 1 && messages[cut].Role == "tool" {
		cut--
	}
	if cut < 1 {
		cut = 1
	}
	return cut
}

// Compact replaces an earlier slice of context with a deterministic local
// digest. It returns true only when it actually archived something.
func (c *modelContext) Compact(force bool) bool {
	if len(c.Messages) <= 2 {
		return false
	}
	messages := c.Messages
	if len(messages) == 0 || messages[0].Role != "system" {
		return false
	}
	cut := findCompactionCut(messages)
	if cut <= 1 {
		return false
	}
	earlier := messages[1:cut]
	if len(earlier) == 0 {
		return false
	}
	if !force && contextChars(earlier) < minCompactionChars {
		return false
	}
	digest := dialogueDigest(earlier)
	note := provider.Message{Role: "user", Content: compactionMessage(digest)}
	next := make([]provider.Message, 0, len(messages)-len(earlier))
	next = append(next, messages[0], note)
	next = append(next, messages[cut:]...)
	c.Messages = next
	c.LastPromptTokens = 0
	return true
}

func (c *modelContext) MaybeCompact(tools []provider.Tool, spec provider.Spec) bool {
	trigger := spec.ContextWindow * config.ContextCompactionPercent / 100
	if trigger <= 0 {
		return false
	}
	if c.EstimateTokens(tools) < trigger {
		return false
	}
	return c.Compact(false)
}

func syntheticMissingResult() string {
	raw, _ := json.Marshal(map[string]any{
		"ok":    false,
		"error": "This tool result was lost when context was repaired; call the tool again if needed.",
	})
	return string(raw)
}

// Repair ensures no orphan tool result or unanswered assistant tool call
// enters a provider request.
func (c *modelContext) Repair() {
	if len(c.Messages) == 0 || c.Messages[0].Role != "system" {
		return
	}
	out := make([]provider.Message, 0, len(c.Messages))
	out = append(out, c.Messages[0])
	open := []provider.ToolCall{}
	closeOpen := func() {
		for _, call := range open {
			out = append(out, provider.Message{Role: "tool", ToolCallID: call.ID, Content: syntheticMissingResult()})
		}
		open = nil
	}
	for _, m := range c.Messages[1:] {
		if m.Role == "assistant" && len(m.ToolCalls) > 0 {
			closeOpen()
			open = append(open, m.ToolCalls...)
			out = append(out, m)
			continue
		}
		if m.Role == "tool" {
			at := -1
			for idx := range open {
				if open[idx].ID == m.ToolCallID {
					at = idx
					break
				}
			}
			if at < 0 {
				continue
			}
			open = append(open[:at], open[at+1:]...)
			out = append(out, m)
			continue
		}
		closeOpen()
		out = append(out, m)
	}
	closeOpen()
	c.Messages = out
}

var contextOverflowPattern = regexp.MustCompile(`(?i)maximum context length|context[_ ]length|too many tokens|prompt is too long|input (is )?too long`)

func isContextOverflow(err error) bool {
	if err == nil {
		return false
	}
	return contextOverflowPattern.MatchString(err.Error())
}
