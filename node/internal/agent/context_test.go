package agent

import (
	"strings"
	"testing"

	"collab/node/internal/config"
	"collab/node/internal/provider"
)

func TestRepairDropsOrphansAndClosesUnansweredToolCalls(t *testing.T) {
	ctx := &modelContext{Messages: []provider.Message{
		{Role: "system", Content: "sys"},
		{Role: "tool", ToolCallID: "orphan", Content: "drop me"},
		{Role: "user", Content: "brief"},
		{Role: "assistant", ToolCalls: []provider.ToolCall{
			{ID: "a", Type: "function", Function: provider.ToolCallFunction{Name: "read", Arguments: `{"path":"a"}`}},
			{ID: "b", Type: "function", Function: provider.ToolCallFunction{Name: "read", Arguments: `{"path":"b"}`}},
		}},
		{Role: "tool", ToolCallID: "a", Content: `{"ok":true}`},
		{Role: "user", Content: "new instruction"},
	}}
	ctx.Repair()
	if len(ctx.Messages) != 6 {
		t.Fatalf("repaired messages = %#v", ctx.Messages)
	}
	roles := []string{}
	for _, m := range ctx.Messages {
		roles = append(roles, m.Role)
	}
	want := []string{"system", "user", "assistant", "tool", "tool", "user"}
	if strings.Join(roles, ",") != strings.Join(want, ",") {
		t.Fatalf("roles = %v", roles)
	}
	missing := ctx.Messages[4]
	if missing.Role != "tool" || missing.ToolCallID != "b" || !strings.Contains(missing.Content, `"ok":false`) {
		t.Fatalf("missing result = %+v", missing)
	}
	if strings.Contains(missing.Content, "orphan") {
		t.Fatal("orphan result was retained")
	}
	if ctx.Messages[3].ToolCallID != "a" {
		t.Fatalf("existing result moved/replaced: %+v", ctx.Messages[3])
	}
}

func TestCompactionNeverSplitsToolBatchAndKeepsRecentContext(t *testing.T) {
	long := strings.Repeat("old dialogue line\n", 1500)
	messages := []provider.Message{
		{Role: "system", Content: "system"},
		{Role: "user", Content: long},
		{Role: "assistant", Content: "old response"},
		{Role: "user", Content: "recent request"},
		{Role: "assistant", ToolCalls: []provider.ToolCall{
			{ID: "call-1", Type: "function", Function: provider.ToolCallFunction{Name: "read", Arguments: `{"path":"a"}`}},
		}},
		{Role: "tool", ToolCallID: "call-1", Content: strings.Repeat("result line\n", 2200)},
	}
	ctx := &modelContext{Messages: append([]provider.Message(nil), messages...)}
	if !ctx.Compact(false) {
		t.Fatal("expected compaction of large context")
	}
	if len(ctx.Messages) < 3 {
		t.Fatalf("compacted messages too short: %d", len(ctx.Messages))
	}
	if !strings.HasPrefix(ctx.Messages[1].Content, compactionNote) {
		t.Fatalf("summary note missing: %q", ctx.Messages[1].Content)
	}
	lostCall, lostResult := true, true
	for i, m := range ctx.Messages {
		if m.Role == "assistant" && len(m.ToolCalls) > 0 {
			if i+1 >= len(ctx.Messages) || ctx.Messages[i+1].Role != "tool" || ctx.Messages[i+1].ToolCallID != m.ToolCalls[0].ID {
				t.Fatalf("tool call not immediately followed by its result: %+v", ctx.Messages)
			}
			lostCall = false
		}
		if m.Role == "tool" && m.ToolCallID == "call-1" {
			lostResult = false
		}
	}
	if lostCall || lostResult {
		t.Fatalf("recent tool batch was split/lost: call=%v result=%v messages=%+v", lostCall, lostResult, ctx.Messages)
	}
	// A second compaction carries the previous digest rather than dropping it.
	ctx.Messages = append([]provider.Message{ctx.Messages[0]}, ctx.Messages[1:]...)
	ctx.Messages = append(ctx.Messages, provider.Message{Role: "user", Content: long})
	ctx.Messages = append(ctx.Messages, provider.Message{Role: "assistant", Content: "more old text"})
	ctx.Messages = append(ctx.Messages, provider.Message{Role: "user", Content: long})
	ctx.Messages = append(ctx.Messages, provider.Message{Role: "assistant", Content: "recent"})
	if !ctx.Compact(true) {
		t.Fatal("second forced compaction did not run")
	}
	foundPrior := false
	for _, m := range ctx.Messages {
		if strings.HasPrefix(m.Content, compactionNote) && strings.Contains(m.Content, "old dialogue line") {
			foundPrior = true
		}
	}
	if !foundPrior {
		t.Fatal("second compaction lost the prior digest")
	}
	// Repair after every compaction must remain a no-op.
	before := len(ctx.Messages)
	ctx.Repair()
	if len(ctx.Messages) != before {
		t.Fatalf("repair changed already-valid compacted context: before=%d after=%d", before, len(ctx.Messages))
	}
}

func TestCompactionSkipsUncompressibleTinyContext(t *testing.T) {
	ctx := &modelContext{Messages: []provider.Message{
		{Role: "system", Content: "sys"},
		{Role: "user", Content: "brief"},
	}}
	if ctx.Compact(true) {
		t.Fatal("empty archive slice should not count as compaction")
	}
	ctx.Messages = append(ctx.Messages, provider.Message{Role: "assistant", Content: "done"})
	if ctx.Compact(false) {
		t.Fatal("tiny context should not be compacted under threshold")
	}
}
func TestMaybeCompactUsesDefaultContextThresholdPercent(t *testing.T) {
	if config.DefaultContextCompactionPercent != 50 {
		t.Fatalf("DefaultContextCompactionPercent = %d, want 50", config.DefaultContextCompactionPercent)
	}
	earlier := strings.Repeat("E", 21_000)
	recent := strings.Repeat("R", 21_000)
	newContext := func() *modelContext {
		return &modelContext{Messages: []provider.Message{
			{Role: "system", Content: "system"},
			{Role: "user", Content: earlier},
			{Role: "assistant", Content: "old"},
			{Role: "user", Content: recent},
		}}
	}
	estimate := newContext().EstimateTokens(nil)
	if estimate <= 0 {
		t.Fatalf("estimate = %d", estimate)
	}
	// Window 2*estimate makes the fixed 50% trigger equal the estimate:
	// equality compacts, while trigger=estimate+1 does not.
	atThreshold := newContext()
	if !atThreshold.MaybeCompact(nil, provider.Spec{ContextWindow: 2 * estimate}) {
		t.Fatal("expected compaction at the default 50% threshold")
	}
	if len(atThreshold.Messages) != 3 || !strings.HasPrefix(atThreshold.Messages[1].Content, compactionNote) {
		t.Fatalf("compacted context = %+v", atThreshold.Messages)
	}
	belowThreshold := newContext()
	if belowThreshold.MaybeCompact(nil, provider.Spec{ContextWindow: 2 * (estimate + 1)}) {
		t.Fatal("compaction ran below the default 50% threshold")
	}
	if len(belowThreshold.Messages) != 4 {
		t.Fatalf("context changed below threshold: %+v", belowThreshold.Messages)
	}
}
