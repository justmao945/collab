package agent

import (
	"encoding/json"
	"math"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

const (
	recentCharLimit    = 20_000
	minCompactionChars = 20_000
	maxDigestChars     = 16_000

	seedCharsPerToken   = 3.0
	minCharsPerToken    = 2.0
	maxCharsPerToken    = 6.0
	oldToolResultBytes  = 16 << 10
	oldToolResultStub   = 2 << 10
	oldToolResultRounds = 3
)

const baseSystemPrompt = `You are a coding Worker running on a managed project on a Collab Agent Node.

Work directly in the project using the provided tools. Inspect relevant files before editing, implement root-cause fixes, keep changes coherent, and verify your work. All file tool paths are relative to the project root. The bash tool runs with the project root as its working directory, but it is not sandboxed: it can access the host user's files and the network. For multi-step briefs, keep a short plan with the todo tool and update it as you work through it.

Do not expose credentials or private data. Do not commit or push unless the user explicitly asks.

FINAL REPORT (REQUIRED): You MUST end with a final assistant report message, never a tool call and never an empty message, including when blocked. The final message must contain these lines:
Summary: <what you did or why you are blocked>
Changes: <changed files or No changes>
Verification: <verification you ran or Not run>
Blockers: <blockers or None>`

// modelContext is the single Worker's live model transcript. It is not a
// public API object and is never shared between Workers.
type modelContext struct {
	Messages         []provider.Message
	LastPromptTokens int

	// CharsPerToken is the calibrated estimate ratio (seed 3.0, clamped to
	// [2,6] after each provider response reports prompt tokens).
	CharsPerToken float64
	// lastPromptChars is the measured character size of the most recent
	// provider request, used for calibration when usage is reported.
	lastPromptChars int
	// ChangedPaths/Todos mirror Worker state at compaction time so the
	// structured digest preserves them.
	ChangedPaths []string
	Todos        []model.WorkerTodo

	// contextThresholdPercent is the frozen per-Worker compaction trigger.
	// summarizer/tools are injected from the Worker setup.
	contextThresholdPercent int
	summarizer              SummarizeFunc
	tools                   []provider.Tool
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

func (c *modelContext) ratio() float64 {
	if c.CharsPerToken < minCharsPerToken || c.CharsPerToken > maxCharsPerToken {
		return seedCharsPerToken
	}
	return c.CharsPerToken
}

// Calibrate updates the chars-per-token ratio from a reported prompt token
// count, clamped to [2.0, 6.0] chars/token. Invalid inputs are ignored.
func (c *modelContext) Calibrate(promptChars, promptTokens int) {
	if promptChars <= 0 || promptTokens <= 0 {
		return
	}
	ratio := float64(promptChars) / float64(promptTokens)
	if ratio < minCharsPerToken {
		ratio = minCharsPerToken
	}
	if ratio > maxCharsPerToken {
		ratio = maxCharsPerToken
	}
	c.CharsPerToken = ratio
}

func (c *modelContext) calibrateFromResult(result provider.Result) {
	if !result.Usage.Reported || result.Usage.PromptTokens <= 0 {
		return
	}
	chars := c.lastPromptChars
	if chars <= 0 {
		chars = contextChars(c.Messages)
	}
	c.Calibrate(chars, result.Usage.PromptTokens)
}

func (c *modelContext) addAssistant(result provider.Result) {
	c.calibrateFromResult(result)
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

// HasAssistantState reports whether any assistant content or tool call has
// been persisted in this context. Provider retries are disabled once true.
func (c *modelContext) HasAssistantState() bool {
	for _, m := range c.Messages {
		if m.Role == "assistant" && (m.Content != "" || m.ReasoningContent != "" || len(m.ToolCalls) > 0) {
			return true
		}
	}
	return false
}

func approxTokensChars(chars int) int {
	if chars <= 0 {
		return 0
	}
	return (chars + 2) / 3
}

func (c *modelContext) requestChars(tools []provider.Tool) int {
	chars := 0
	for _, m := range c.Messages {
		chars += messageChars(m)
	}
	for _, tool := range tools {
		if raw, err := json.Marshal(tool); err == nil {
			chars += len(raw)
		}
	}
	return chars
}

// EstimateTokens uses the calibrated chars-per-token ratio. Reported prompt
// usage is used when larger.
func (c *modelContext) EstimateTokens(tools []provider.Tool) int {
	chars := c.requestChars(tools)
	c.lastPromptChars = chars
	est := 0
	if chars > 0 {
		est = int(math.Ceil(float64(chars) / c.ratio()))
	}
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
	for _, img := range m.Images {
		chars += len(img.MimeType) + len(img.Data)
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

// Compact replaces an earlier slice of context with an LLM-assisted summary
// (falling back to the deterministic local digest). It returns true only when
// it actually archived something.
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
	digest := c.compactDigest(earlier)
	note := provider.Message{Role: "user", Content: compactionMessage(digest)}
	next := make([]provider.Message, 0, len(messages)-len(earlier))
	next = append(next, messages[0], note)
	next = append(next, messages[cut:]...)
	c.Messages = next
	c.LastPromptTokens = 0
	c.lastPromptChars = 0
	c.LastPromptTokens = c.EstimateTokens(c.tools)
	return true
}

func (c *modelContext) MaybeCompact(tools []provider.Tool, spec provider.Spec) bool {
	percent := c.contextThresholdPercent
	if percent <= 0 {
		percent = config.DefaultContextCompactionPercent
	}
	trigger := spec.ContextWindow * percent / 100
	if trigger <= 0 {
		return false
	}
	if c.EstimateTokens(tools) < trigger {
		return false
	}
	c.tools = tools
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

func truncateUTF8String(s string, max int) string {
	if len(s) <= max {
		return s
	}
	if max <= 0 {
		return ""
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}

func elideDigest(digest string, max int) string {
	if len(digest) <= max {
		return digest
	}
	head := max / 3
	tail := max - head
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
