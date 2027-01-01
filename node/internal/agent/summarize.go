package agent

import (
	"context"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"collab/node/internal/model"
	"collab/node/internal/provider"
)

const (
	summarizeTimeout       = 90 * time.Second
	summarizeMinRunes      = 50
	summarizeMaxToolResult = 4000
	summarizeMaxAssistant  = 8000
	summarizeMaxToolArgs   = 500
	summarizeMaxTranscript = 240_000
)

// SummarizeFunc produces a compact conversation summary for earlier messages.
// Returning an empty string (or a result shorter than the minimum) means the
// summarizer is unavailable and compaction falls back to the local digest.
type SummarizeFunc func(ctx context.Context, earlier []model.ContextMessage, previousDigest string) string

const summarizeSystemPrompt = `你是一个对话上下文压缩摘要器。请把给定的 Worker 对话历史压缩成一份紧凑、信息密集的 Markdown 结构化摘要。
输出必须跟随对话的主要语言（中文对话用中文，英文对话用英文）。
摘要必须包含以下小节：
## 目标与约束
## 关键决策与方案
## 已检查/修改的文件与代码结论
## 重要工具结果与错误教训
## 未完成事项与下一步

要求：
- 保留具体细节：文件路径、函数/符号名、ID、参数值、关键数值、错误原因与修复方式。
- 不要写空泛套话，不要省略尚未完成的工作和下一步。
- 如果提供了“上一次摘要”，请把它的重要内容融合更新到本次摘要，不要重复嵌套或丢失未完成事项。
- 只输出摘要正文，不要额外解释，不要包含工具调用。`

// newProviderSummarizer builds the production LLM summarizer over the Worker's
// provider/model streamer. The summary request carries no tools and is sent as
// one system plus one user message containing a serialized transcript.
func newProviderSummarizer(streamer provider.Streamer, spec provider.Spec, sessionID string) SummarizeFunc {
	if streamer == nil {
		return nil
	}
	sessionID = strings.TrimSpace(sessionID)
	if sessionID == "" {
		sessionID = "collab-compaction"
	}
	return func(ctx context.Context, earlier []model.ContextMessage, previousDigest string) string {
		if ctx == nil {
			ctx = context.Background()
		}
		effort := "low"
		hasLow := false
		for _, allowed := range spec.Efforts {
			if allowed == "low" {
				hasLow = true
				break
			}
		}
		if !hasLow {
			resolved, err := provider.ResolveEffort(spec, "")
			if err != nil {
				return ""
			}
			effort = resolved
		}
		req := provider.Request{
			Provider:  spec.Provider,
			ModelID:   spec.ModelID,
			Effort:    effort,
			SessionID: sessionID,
			Messages: []provider.Message{
				{Role: "system", Content: summarizeSystemPrompt},
				{Role: "user", Content: buildSummarizeInput(earlier, previousDigest)},
			},
			Tools:        nil,
			DisableRetry: true,
		}
		sctx, cancel := context.WithTimeout(ctx, summarizeTimeout)
		defer cancel()
		result, err := streamer.Stream(sctx, req, nil)
		if err != nil {
			return ""
		}
		if result.FinishReason != "" && result.FinishReason != "stop" {
			return ""
		}
		summary, ok := validSummaryText(result.Message.Content)
		if !ok {
			return ""
		}
		return summary
	}
}

func validSummaryText(raw string) (string, bool) {
	summary := strings.TrimSpace(raw)
	if utf8.RuneCountInString(summary) < summarizeMinRunes {
		return "", false
	}
	return elideDigestWithin(summary, maxDigestChars), true
}

func buildSummarizeInput(earlier []model.ContextMessage, previousDigest string) string {
	previous := strings.TrimSpace(previousDigest)
	if previous == "" {
		previous = "(无)"
	}
	transcript := clipTranscript(serializeSummaryTranscript(earlier), summarizeMaxTranscript)
	return "[上一次摘要]\n" + previous + "\n\n[待压缩对话历史]\n" + transcript
}

func serializeSummaryTranscript(earlier []model.ContextMessage) string {
	callNames := map[string]string{}
	var b strings.Builder
	writeBlock := func(block string) {
		if block == "" {
			return
		}
		b.WriteString(block)
		b.WriteString("\n\n")
	}
	for _, m := range earlier {
		switch m.Role {
		case "user":
			content := strings.TrimSpace(m.Content)
			if content == "" || strings.HasPrefix(content, compactionNote) {
				continue
			}
			writeBlock("[用户] " + content)
		case "assistant":
			calls := make([]string, 0, len(m.ToolCalls))
			for _, call := range m.ToolCalls {
				if call.ID != "" && call.Function.Name != "" {
					callNames[call.ID] = call.Function.Name
				}
				args := strings.TrimSpace(call.Function.Arguments)
				args = truncateUTF8String(args, summarizeMaxToolArgs)
				name := call.Function.Name
				if name == "" {
					name = "unknown"
				}
				calls = append(calls, name+"("+args+")")
			}
			text := strings.TrimSpace(m.Content)
			if text != "" {
				text = truncateUTF8String(text, summarizeMaxAssistant)
			}
			if text == "" && len(calls) == 0 {
				continue
			}
			var line strings.Builder
			line.WriteString("[助手] ")
			if text != "" {
				line.WriteString(text)
			}
			for _, call := range calls {
				if text != "" || line.Len() > len("[助手] ") {
					line.WriteString(" ")
				}
				line.WriteString("(调用工具: ")
				line.WriteString(call)
				line.WriteString(")")
			}
			writeBlock(line.String())
		case "tool":
			name := callNames[m.ToolCallID]
			if name == "" {
				name = m.ToolCallID
			}
			if name == "" {
				name = "unknown"
			}
			content := truncateUTF8String(m.Content, summarizeMaxToolResult)
			writeBlock("[工具结果 " + name + "] " + content)
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

func clipTranscript(transcript string, max int) string {
	if len(transcript) <= max {
		return transcript
	}
	if max <= 64 {
		return truncateUTF8String(transcript, max)
	}
	const noteReserve = 64
	headMax := (max - noteReserve) / 4
	tailMax := max - noteReserve - headMax
	head := truncateUTF8String(transcript, headMax)
	tailStart := len(transcript) - tailMax
	if tailStart < 0 {
		tailStart = 0
	}
	for tailStart < len(transcript) && !utf8.RuneStart(transcript[tailStart]) {
		tailStart++
	}
	tail := transcript[tailStart:]
	omitted := len(transcript) - len(head) - len(tail)
	note := fmt.Sprintf("\n\n[… 中间省略 %d 字符 …]\n\n", omitted)
	out := head + note + tail
	if len(out) > max {
		return truncateUTF8String(out, max)
	}
	return out
}

// elideDigestWithin keeps head and tail while omitting the middle, bounding the
// returned string to max bytes including the omission marker.
func elideDigestWithin(text string, max int) string {
	if len(text) <= max {
		return text
	}
	if max <= 128 {
		return truncateUTF8String(text, max)
	}
	elided := elideDigest(text, max-96)
	if len(elided) <= max {
		return elided
	}
	return truncateUTF8String(text, max)
}

func previousCompactionDigest(earlier []provider.Message) string {
	for i := len(earlier) - 1; i >= 0; i-- {
		m := earlier[i]
		if m.Role != "user" {
			continue
		}
		content := strings.TrimSpace(m.Content)
		if !strings.HasPrefix(content, compactionNote) {
			continue
		}
		if d := strings.TrimSpace(priorDigest(content)); d != "" {
			return stripPersistentState(d)
		}
	}
	return ""
}

// stripPersistentState removes the code-generated exact state blocks from a
// previous digest so a later LLM summary fuses only the narrative body.
func stripPersistentState(digest string) string {
	d := strings.TrimSpace(digest)
	if !strings.HasPrefix(d, "[changed paths]") {
		return d
	}
	idx := strings.Index(d, "\n[todo state]\n")
	if idx < 0 {
		return d
	}
	rest := d[idx+len("\n[todo state]\n"):]
	sep := strings.Index(rest, "\n\n")
	if sep < 0 {
		return ""
	}
	return strings.TrimSpace(rest[sep+2:])
}

// compactDigest tries the injected LLM summarizer first and falls back to the
// deterministic local digest when it fails, times out, or returns too little.
func (c *modelContext) compactDigest(earlier []provider.Message) string {
	if c.summarizer != nil {
		previous := previousCompactionDigest(earlier)
		raw := c.summarizer(context.Background(), providerMessagesToContext(earlier), previous)
		if summary, ok := validSummaryText(raw); ok {
			return c.llmDigest(summary)
		}
	}
	return c.structuredDigest(earlier)
}

func (c *modelContext) llmDigest(summary string) string {
	state := c.persistentStateDigest()
	summary = elideDigestWithin(summary, maxDigestChars)
	if state == "" {
		return summary
	}
	remaining := maxDigestChars - len(state) - 2
	if remaining < 1 {
		return elideDigestWithin(state, maxDigestChars)
	}
	if len(summary) > remaining {
		summary = elideDigestWithin(summary, remaining)
	}
	return state + "\n\n" + summary
}

func (s *workerSetup) configureContext(mc *modelContext) {
	if s == nil || mc == nil {
		return
	}
	mc.contextThresholdPercent = s.contextThresholdPercent
	mc.summarizer = s.summarizer
	mc.tools = s.toolDefs
}
