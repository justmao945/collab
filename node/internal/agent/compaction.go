package agent

import (
	"strings"

	"collab/node/internal/provider"
)

const (
	digestRecentToolResults = 4
	digestToolResultBytes   = 2 << 10
	digestChangedMax        = 1024
	digestTodosMax          = 2048
	digestDecisionsMax      = 1600
)

// dialogueDigest concatenates user/assistant text and carries forward any
// previous compaction digest, bounded to maxDigestChars.
func dialogueDigest(messages []provider.Message) string {
	blocks := make([]string, 0)
	for _, m := range messages {
		switch m.Role {
		case "user":
			content := strings.TrimSpace(m.Content)
			if strings.HasPrefix(content, compactionNote) {
				if d := strings.TrimSpace(priorDigest(content)); d != "" {
					if d = stripPersistentState(d); d != "" {
						blocks = append(blocks, d)
					}
				}
				continue
			}
			if content != "" {
				blocks = append(blocks, "[user]\n"+m.Content)
			}
		case "assistant":
			if strings.TrimSpace(m.Content) != "" {
				blocks = append(blocks, "[assistant]\n"+m.Content)
			}
		}
	}
	digest := strings.Join(blocks, "\n\n")
	return elideDigest(digest, maxDigestChars)
}

// writePersistentStateDigest writes the exact code-owned changed paths and
// todo state blocks shared by local and LLM-assisted compaction.
func (c *modelContext) writePersistentStateDigest(b *strings.Builder) {
	b.WriteString("[changed paths]\n")
	if len(c.ChangedPaths) == 0 {
		b.WriteString("(none)\n")
	} else {
		seen := map[string]bool{}
		list := make([]string, 0, len(c.ChangedPaths))
		for _, p := range c.ChangedPaths {
			if p == "" || seen[p] {
				continue
			}
			seen[p] = true
			list = append(list, p)
		}
		b.WriteString(truncateUTF8String(strings.Join(list, "\n"), digestChangedMax))
		b.WriteString("\n")
	}

	b.WriteString("\n[todo state]\n")
	if len(c.Todos) == 0 {
		b.WriteString("(none)\n")
	} else {
		var t strings.Builder
		for _, item := range c.Todos {
			t.WriteString("- [")
			t.WriteString(item.Status)
			t.WriteString("] ")
			t.WriteString(item.Content)
			t.WriteString("\n")
		}
		b.WriteString(truncateUTF8String(t.String(), digestTodosMax))
	}
}

func (c *modelContext) persistentStateDigest() string {
	var b strings.Builder
	c.writePersistentStateDigest(&b)
	return strings.TrimRight(b.String(), "\n")
}

// structuredDigest preserves changed paths, todo state, key decisions, the
// last N tool results' first 2 KiB, and the carried-forward conversation.
func (c *modelContext) structuredDigest(earlier []provider.Message) string {
	var b strings.Builder
	c.writePersistentStateDigest(&b)

	b.WriteString("\n[key decisions]\n")
	decisions := extractDecisions(earlier)
	if decisions == "" {
		b.WriteString("(none)\n")
	} else {
		b.WriteString(truncateUTF8String(decisions, digestDecisionsMax))
		b.WriteString("\n")
	}

	b.WriteString("\n[recent tool results]\n")
	recent := recentToolResults(earlier, digestRecentToolResults)
	if len(recent) == 0 {
		b.WriteString("(none)\n")
	} else {
		for _, m := range recent {
			content := truncateUTF8String(m.Content, digestToolResultBytes)
			b.WriteString("[tool ")
			b.WriteString(m.ToolCallID)
			b.WriteString("]\n")
			b.WriteString(content)
			if len(m.Content) > digestToolResultBytes {
				b.WriteString("\n[result truncated]")
			}
			b.WriteString("\n")
		}
	}

	b.WriteString("\n[conversation]\n")
	convo := dialogueDigest(earlier)
	remaining := maxDigestChars - b.Len()
	if remaining > 0 && convo != "" {
		b.WriteString(elideDigest(convo, remaining))
	}
	return elideDigest(strings.TrimRight(b.String(), "\n"), maxDigestChars)
}

func recentToolResults(messages []provider.Message, n int) []provider.Message {
	out := make([]provider.Message, 0, n)
	for i := len(messages) - 1; i >= 0 && len(out) < n; i-- {
		if messages[i].Role == "tool" && messages[i].Content != "" {
			out = append(out, messages[i])
		}
	}
	for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
		out[i], out[j] = out[j], out[i]
	}
	return out
}

var decisionMarkers = []string{
	"decision", "decided", "chose", "choose", "plan", "approach", "root cause",
	"will ", "next step", "implement", "strategy",
}

func extractDecisions(messages []provider.Message) string {
	var lines []string
	seen := map[string]bool{}
	lastAssistant := ""
	for _, m := range messages {
		if m.Role != "assistant" || strings.TrimSpace(m.Content) == "" {
			continue
		}
		lastAssistant = strings.TrimSpace(m.Content)
		for _, raw := range strings.Split(m.Content, "\n") {
			line := strings.TrimSpace(raw)
			if line == "" {
				continue
			}
			lower := strings.ToLower(line)
			matched := false
			for _, marker := range decisionMarkers {
				if strings.Contains(lower, marker) {
					matched = true
					break
				}
			}
			if !matched || seen[line] {
				continue
			}
			seen[line] = true
			lines = append(lines, line)
			if len(lines) >= 12 {
				break
			}
		}
		if len(lines) >= 12 {
			break
		}
	}
	if len(lines) == 0 {
		if lastAssistant == "" {
			return ""
		}
		return truncateUTF8String(lastAssistant, 800)
	}
	return truncateUTF8String(strings.Join(lines, "\n"), digestDecisionsMax)
}

// ShrinkOldToolResults stubs tool results older than the last three assistant
// rounds whose content exceeds 16 KiB down to their first 2 KiB plus a marker.
// It returns true only when something changed.
func (c *modelContext) ShrinkOldToolResults() bool {
	var assistants []int
	for i, m := range c.Messages {
		if m.Role == "assistant" {
			assistants = append(assistants, i)
		}
	}
	if len(assistants) <= oldToolResultRounds {
		return false
	}
	recentStart := assistants[len(assistants)-oldToolResultRounds]
	changed := false
	for i := 1; i < recentStart; i++ {
		m := &c.Messages[i]
		if m.Role != "tool" || len(m.Content) <= oldToolResultBytes {
			continue
		}
		m.Content = truncateUTF8String(m.Content, oldToolResultStub) + "\n[older result truncated]"
		changed = true
	}
	return changed
}
