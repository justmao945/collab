package agent

import (
	"context"
	"errors"
	"strings"
	"testing"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func compactionFixture(percent int) *modelContext {
	earlier := strings.Repeat("E", 21_000)
	recent := strings.Repeat("R", 21_000)
	return &modelContext{
		contextThresholdPercent: percent,
		Messages: []provider.Message{
			{Role: "system", Content: "system"},
			{Role: "user", Content: earlier},
			{Role: "assistant", Content: "old"},
			{Role: "user", Content: recent},
		},
	}
}

func TestMaybeCompactUsesFrozenContextThresholdPercent(t *testing.T) {
	estimate := compactionFixture(0).EstimateTokens(nil)
	if estimate <= 0 {
		t.Fatalf("estimate = %d", estimate)
	}

	// 20%: equality at the configured trigger compacts, one token below does not.
	window20 := 5 * estimate
	at20 := compactionFixture(20)
	if !at20.MaybeCompact(nil, provider.Spec{ContextWindow: window20}) {
		t.Fatal("configured 20% threshold did not compact at equality")
	}
	if len(at20.Messages) != 3 || !strings.HasPrefix(at20.Messages[1].Content, compactionNote) {
		t.Fatalf("compacted context = %+v", at20.Messages)
	}
	below20 := compactionFixture(20)
	if below20.MaybeCompact(nil, provider.Spec{ContextWindow: 5 * (estimate + 1)}) {
		t.Fatal("compaction ran below the configured 20% threshold")
	}

	// 80%: a 50% occupied window does not trigger.
	no80 := compactionFixture(80)
	if no80.MaybeCompact(nil, provider.Spec{ContextWindow: 2 * estimate}) {
		t.Fatal("configured 80% threshold compacted at 50% occupancy")
	}
	if len(no80.Messages) != 4 {
		t.Fatalf("context changed below 80%% threshold: %+v", no80.Messages)
	}
	// At/above 80% occupancy the configured threshold triggers.
	window80 := (5*estimate + 3) / 4
	if window80*80/100 < estimate {
		window80++
	}
	if !compactionFixture(80).MaybeCompact(nil, provider.Spec{ContextWindow: window80}) {
		t.Fatal("configured 80% threshold did not compact at 80% occupancy")
	}

	// Unset frozen threshold keeps the default 50 behavior.
	if config.DefaultContextCompactionPercent != 50 {
		t.Fatalf("DefaultContextCompactionPercent = %d, want 50", config.DefaultContextCompactionPercent)
	}
	def := compactionFixture(0)
	if !def.MaybeCompact(nil, provider.Spec{ContextWindow: 2 * estimate}) {
		t.Fatal("unset threshold did not use default 50%")
	}
}

func summaryCompactionFixture(summaryBody string, responses *[]string, seenPrevious *[]string, seenEarlier *[][]model.ContextMessage) *modelContext {
	messages := []provider.Message{
		{Role: "system", Content: "system"},
		{Role: "user", Content: strings.Repeat("old dialogue line\n", 1500)},
		{Role: "assistant", Content: "Decision: use approach alpha"},
		{Role: "user", Content: strings.Repeat("recent suffix line\n", 1200)},
		{Role: "assistant", ToolCalls: []provider.ToolCall{{
			ID: "call-1", Type: "function",
			Function: provider.ToolCallFunction{Name: "read", Arguments: `{"path":"a.go"}`},
		}}},
		{Role: "tool", ToolCallID: "call-1", Content: strings.Repeat("tool output ", 250)},
	}
	mc := &modelContext{
		ChangedPaths:            []string{"a.go", "b.txt"},
		Todos:                   []model.WorkerTodo{{Content: "implement feature", Status: "in_progress"}},
		Messages:                messages,
		LastPromptTokens:        123456,
		contextThresholdPercent: 50,
	}
	call := 0
	mc.summarizer = func(ctx context.Context, earlier []model.ContextMessage, previous string) string {
		call++
		if seenEarlier != nil {
			*seenEarlier = append(*seenEarlier, earlier)
		}
		if seenPrevious != nil {
			*seenPrevious = append(*seenPrevious, previous)
		}
		idx := call - 1
		if idx >= len(*responses) {
			idx = len(*responses) - 1
		}
		return (*responses)[idx]
	}
	return mc
}

func validStoreContext(mc *modelContext) error {
	return store.ValidateWorkerContext(
		model.WorkerRecord{Worker: model.Worker{ID: "w-summary", Title: "Summary task", Status: "running"}},
		model.WorkerContext{
			Messages: providerMessagesToContext(mc.Messages), AwaitingModel: true,
			LastPromptTokens: mc.LastPromptTokens,
		},
	)
}

func TestCompactUsesLLMSummaryWithExactStateSuffixAndCarryForward(t *testing.T) {
	summaryBody := "## 目标与约束\n跟踪 a.go 与 b.txt 的修复，Foo 返回 42。\n" +
		"## 关键决策与方案\n采用方案 alpha 修复根因。\n" +
		"## 已检查/修改的文件与代码结论\na.go 中 Foo 需要处理空值。\n" +
		"## 重要工具结果与错误教训\n读取失败源于权限不足。\n" +
		"## 未完成事项与下一步\n补齐测试并验证。"
	secondSummary := "## 目标与约束\n第二轮融合摘要 NEW-SUMMARY-MARKER。\n" +
		"## 关键决策与方案\n继续采用方案 alpha。\n" +
		"## 未完成事项与下一步\n完成剩余验证。"
	responses := []string{summaryBody, secondSummary}
	var seenPrevious []string
	var seenEarlier [][]model.ContextMessage
	mc := summaryCompactionFixture(summaryBody, &responses, &seenPrevious, &seenEarlier)
	original := append([]provider.Message(nil), mc.Messages...)

	if !mc.Compact(true) {
		t.Fatal("LLM summarizer compaction did not run")
	}
	if len(mc.Messages) < 3 || mc.Messages[0].Role != "system" || mc.Messages[1].Role != "user" {
		t.Fatalf("compacted roles invalid: %+v", mc.Messages)
	}
	if !strings.HasPrefix(mc.Messages[1].Content, compactionNote) {
		t.Fatalf("summary note missing: %q", mc.Messages[1].Content)
	}
	tail := mc.Messages[2:]
	if len(tail) != len(original)-3 {
		t.Fatalf("tail length = %d, want %d", len(tail), len(original)-3)
	}
	for i := range tail {
		if tail[i].Role != original[i+3].Role || tail[i].Content != original[i+3].Content {
			t.Fatalf("suffix changed at %d: %+v", i, tail[i])
		}
	}
	digest := priorDigest(mc.Messages[1].Content)
	for _, want := range []string{
		"[changed paths]", "a.go", "b.txt", "[todo state]", "- [in_progress] implement feature",
		"## 目标与约束", "Foo 返回 42", "补齐测试",
	} {
		if !strings.Contains(digest, want) {
			t.Fatalf("hybrid digest missing %q:\n%s", want, digest)
		}
	}
	if _, ok := validSummaryText(summaryBody); !ok {
		t.Fatal("fixture summary should be valid")
	}
	if mc.LastPromptTokens <= 0 || mc.LastPromptTokens == 123456 {
		t.Fatalf("compaction token estimate not updated: %d", mc.LastPromptTokens)
	}
	if err := validStoreContext(mc); err != nil {
		t.Fatalf("compacted context failed store validation: %v", err)
	}
	if len(seenEarlier) != 1 || len(seenEarlier[0]) == 0 || seenExistingCompaction(seenEarlier[0]) {
		t.Fatalf("summarizer earlier input = %+v", seenEarlier)
	}

	// A second compaction fuses the pure previous digest (no wrappers/state).
	mc.Messages = append(mc.Messages,
		provider.Message{Role: "user", Content: strings.Repeat("second round context\n", 1200)},
		provider.Message{Role: "assistant", Content: "second decision"},
		provider.Message{Role: "user", Content: strings.Repeat("second recent suffix\n", 1200)},
	)
	if !mc.Compact(true) {
		t.Fatal("second LLM summarizer compaction did not run")
	}
	if len(seenPrevious) != 2 {
		t.Fatalf("summarizer previous calls = %d, want 2", len(seenPrevious))
	}
	if strings.TrimSpace(seenPrevious[1]) != strings.TrimSpace(summaryBody) {
		t.Fatalf("previous digest = %q, want pure prior summary", seenPrevious[1])
	}
	if strings.Contains(seenPrevious[1], "<context-digest>") || strings.Contains(seenPrevious[1], "[changed paths]") {
		t.Fatalf("previous digest leaked wrapper/state: %q", seenPrevious[1])
	}
	secondDigest := priorDigest(mc.Messages[1].Content)
	if !strings.Contains(secondDigest, "NEW-SUMMARY-MARKER") {
		t.Fatalf("second digest missing LLM summary: %s", secondDigest)
	}
	if strings.Count(secondDigest, "[changed paths]") != 1 || strings.Count(secondDigest, "[todo state]") != 1 {
		t.Fatalf("state blocks duplicated or missing: %s", secondDigest)
	}
	if len(secondDigest) > maxDigestChars {
		t.Fatalf("digest length = %d, exceeds %d", len(secondDigest), maxDigestChars)
	}
	if err := validStoreContext(mc); err != nil {
		t.Fatalf("second compacted context failed store validation: %v", err)
	}
}

func seenExistingCompaction(messages []model.ContextMessage) bool {
	for _, m := range messages {
		if m.Role == "user" && strings.HasPrefix(strings.TrimSpace(m.Content), compactionNote) {
			return true
		}
	}
	return false
}

func TestCompactFallsBackToLocalDigestWhenSummarizerEmptyOrShort(t *testing.T) {
	for name, raw := range map[string]string{
		"empty":      "",
		"short":      "太短",
		"whitespace": "   \n\t  ",
	} {
		t.Run(name, func(t *testing.T) {
			responses := []string{raw}
			mc := summaryCompactionFixture(raw, &responses, nil, nil)
			if !mc.Compact(true) {
				t.Fatal("fallback compaction did not run")
			}
			digest := priorDigest(mc.Messages[1].Content)
			for _, want := range []string{
				"[changed paths]", "a.go", "b.txt", "[todo state]", "implement feature",
				"[key decisions]", "use approach alpha", "[recent tool results]", "[conversation]",
				"old dialogue line",
			} {
				if !strings.Contains(digest, want) {
					t.Fatalf("local fallback digest missing %q:\n%s", want, digest)
				}
			}
			if mc.LastPromptTokens <= 0 || mc.LastPromptTokens == 123456 {
				t.Fatalf("fallback token estimate not updated: %d", mc.LastPromptTokens)
			}
			if err := validStoreContext(mc); err != nil {
				t.Fatalf("fallback context invalid: %v", err)
			}
		})
	}
}

func TestProviderSummarizerRequestShapeLimitsAndFailure(t *testing.T) {
	spec, ok := provider.Lookup("opencode-go", "deepseek-v4.1-flash")
	if !ok {
		t.Fatal("spec lookup failed")
	}
	summaryBody := strings.Repeat("摘要正文保留文件路径与关键数值。", 6)
	var got provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		got = req
		return provider.Result{
			Message:      provider.Message{Role: "assistant", Content: "  " + summaryBody + "  "},
			FinishReason: "stop",
		}, nil
	})
	earlier := []model.ContextMessage{
		{Role: "user", Content: strings.Repeat("U", 1000)},
		{Role: "assistant", Content: strings.Repeat("A", 9000), ToolCalls: []model.ContextToolCall{{
			ID: "c1", Function: model.ContextToolFunction{Name: "read", Arguments: strings.Repeat("R", 6000)},
		}}},
		{Role: "tool", ToolCallID: "c1", Content: strings.Repeat("T", 5000)},
	}
	summarize := newProviderSummarizer(streamer, spec, "worker-summarize-session")
	out := summarize(context.Background(), earlier, "OLD")
	if out != summaryBody {
		t.Fatalf("summary output = %q, want trimmed body", out)
	}
	if got.Provider != spec.Provider || got.ModelID != spec.ModelID || got.Effort != "low" ||
		got.SessionID != "worker-summarize-session" || !got.DisableRetry || len(got.Tools) != 0 {
		t.Fatalf("summarize request shape = %+v", got)
	}
	if len(got.Messages) != 2 || got.Messages[0].Role != "system" || got.Messages[1].Role != "user" {
		t.Fatalf("summarize messages roles = %+v", got.Messages)
	}
	if !strings.Contains(got.Messages[0].Content, "目标与约束") || !strings.Contains(got.Messages[0].Content, "未完成事项与下一步") {
		t.Fatalf("summarize system prompt = %q", got.Messages[0].Content)
	}
	input := got.Messages[1].Content
	for _, want := range []string{"OLD", "[用户] " + strings.Repeat("U", 1000), "[助手] ", "(调用工具: read(", "[工具结果 read] "} {
		if !strings.Contains(input, want) {
			t.Fatalf("summarize input missing %q:\n%s", want, input)
		}
	}
	if strings.Count(input, "A") > summarizeMaxAssistant {
		t.Fatalf("assistant text not truncated: %d", strings.Count(input, "A"))
	}
	if strings.Count(input, "T") > summarizeMaxToolResult {
		t.Fatalf("tool result not truncated: %d", strings.Count(input, "T"))
	}
	if strings.Count(input, "R") > summarizeMaxToolArgs {
		t.Fatalf("tool args not truncated: %d", strings.Count(input, "R"))
	}
	for _, m := range got.Messages {
		if m.Role == "tool" {
			t.Fatalf("raw tool role sent to provider: %+v", got.Messages)
		}
	}

	// Long transcripts keep head 1/4 and tail 3/4 with a middle omission note.
	var huge []model.ContextMessage
	for i := 0; i < 60; i++ {
		huge = append(huge, model.ContextMessage{Role: "user", Content: strings.Repeat("Z", 10_000)})
	}
	var hugeReq provider.Request
	hugeStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		hugeReq = req
		return provider.Result{Message: provider.Message{Role: "assistant", Content: summaryBody}, FinishReason: "stop"}, nil
	})
	if out := newProviderSummarizer(hugeStreamer, spec, "s")(context.Background(), huge, ""); out != summaryBody {
		t.Fatalf("huge transcript summary = %q", out)
	}
	hugeInput := hugeReq.Messages[1].Content
	if !strings.Contains(hugeInput, "中间省略") {
		t.Fatal("huge transcript did not note middle omission")
	}
	header := "[上一次摘要]\n(无)\n\n[待压缩对话历史]\n"
	if len(hugeInput) > len(header)+summarizeMaxTranscript {
		t.Fatalf("huge transcript length = %d, exceeds cap", len(hugeInput))
	}
	if !strings.HasPrefix(hugeInput[len(header):], "[用户] Z") || !strings.HasSuffix(hugeInput, "Z") {
		t.Fatal("huge transcript did not keep head and tail")
	}

	// Failures and too-short outputs return empty so compaction falls back.
	for name, s := range map[string]provider.Streamer{
		"error": streamFunc(func(context.Context, provider.Request, func()) (provider.Result, error) {
			return provider.Result{}, errors.New("summarizer unavailable")
		}),
		"short": streamFunc(func(context.Context, provider.Request, func()) (provider.Result, error) {
			return provider.Result{Message: provider.Message{Role: "assistant", Content: "too short"}, FinishReason: "stop"}, nil
		}),
		"length": streamFunc(func(context.Context, provider.Request, func()) (provider.Result, error) {
			return provider.Result{Message: provider.Message{Role: "assistant", Content: summaryBody}, FinishReason: "length"}, nil
		}),
	} {
		if out := newProviderSummarizer(s, spec, "s")(context.Background(), earlier, ""); out != "" {
			t.Fatalf("%s summarizer output = %q, want empty", name, out)
		}
	}

	// Models without low fall back to the spec default effort.
	noLow := spec
	noLow.Efforts = []string{"high"}
	noLow.DefaultEffort = "high"
	var fallbackReq provider.Request
	noLowStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		fallbackReq = req
		return provider.Result{Message: provider.Message{Role: "assistant", Content: summaryBody}, FinishReason: "stop"}, nil
	})
	_ = newProviderSummarizer(noLowStreamer, noLow, "s")(context.Background(), earlier, "")
	if fallbackReq.Effort != "high" {
		t.Fatalf("fallback effort = %q, want high", fallbackReq.Effort)
	}
}
