package agent

import (
	"context"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func contentTypeSummarizerRequest(req provider.Request) bool {
	return len(req.Tools) == 0 && len(req.Messages) > 0 && req.Messages[0].Role == "system"
}

func TestLLMSummaryCompactionPersistsAcrossRestartAndReplay(t *testing.T) {
	summaryText := "## 目标与约束\n跟踪 changed.txt 的修复 LLM-MARKER-摘要。\n" +
		"## 关键决策与方案\n采用模型摘要方案。\n" +
		"## 已检查/修改的文件与代码结论\nchanged.txt 已写入。\n" +
		"## 重要工具结果与错误教训\n无错误。\n" +
		"## 未完成事项与下一步\n完成验证。"
	var mu sync.Mutex
	var normalReqs, summaryReqs []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if contentTypeSummarizerRequest(req) {
			mu.Lock()
			summaryReqs = append(summaryReqs, req)
			mu.Unlock()
			return provider.Result{
				Message:      provider.Message{Role: "assistant", Content: summaryText},
				FinishReason: "stop",
			}, nil
		}
		mu.Lock()
		normalReqs = append(normalReqs, req)
		n := len(normalReqs)
		mu.Unlock()
		switch n {
		case 1:
			return toolResult("call-write", "write", map[string]any{
				"path": "changed.txt", "content": strings.Repeat("x", 25000),
			}, "tool_calls"), nil
		case 2:
			return toolResult("call-truncated", "write", map[string]any{
				"path": "never.txt", "content": "bad\n",
			}, "length"), nil
		default:
			return finalResult("recovered with LLM summary", "stop"), nil
		}
	})
	env := newAgentEnv(t, streamer, "write large then compact", config.DefaultLimits())
	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	rec.Todos = []model.WorkerTodo{{Content: "finish summary verification", Status: "in_progress"}}
	rec.ContextThresholdPercent = config.DefaultContextCompactionPercent
	if err := env.st.UpdateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	env.sup.testCrash = func(stage string) bool { return stage == "context_compacted" }
	env.start()
	waitRuntimeGone(t, env.sup)

	mu.Lock()
	if len(normalReqs) != 2 || len(summaryReqs) != 1 {
		t.Fatalf("normal=%d summary=%d requests", len(normalReqs), len(summaryReqs))
	}
	summaryReq := summaryReqs[0]
	mu.Unlock()
	if summaryReq.Provider != "opencode-go" || summaryReq.ModelID != "deepseek-v4.1-flash" ||
		summaryReq.Effort != "low" || summaryReq.SessionID == "" || !summaryReq.DisableRetry ||
		len(summaryReq.Tools) != 0 || len(summaryReq.Messages) != 2 ||
		summaryReq.Messages[0].Role != "system" || summaryReq.Messages[1].Role != "user" {
		t.Fatalf("summary request shape = %+v", summaryReq)
	}
	for _, m := range summaryReq.Messages {
		if m.Role == "tool" {
			t.Fatalf("summary request leaked tool role: %+v", summaryReq.Messages)
		}
	}

	rec, err = env.st.GetWorker(env.id)
	if err != nil || rec.Status != "running" {
		t.Fatalf("worker after compaction crash = %+v err=%v", rec.Worker, err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil || !wc.AwaitingModel || len(wc.ToolCalls) != 0 {
		t.Fatalf("compacted context = %+v err=%v", wc, err)
	}
	if err := store.ValidateWorkerContext(rec, wc); err != nil {
		t.Fatalf("compacted context invalid: %v", err)
	}
	if len(wc.Messages) < 3 || wc.Messages[0].Role != "system" || wc.Messages[1].Role != "user" ||
		!strings.HasPrefix(wc.Messages[1].Content, compactionNote) {
		t.Fatalf("compacted message shape = %+v", wc.Messages)
	}
	digest := priorDigest(wc.Messages[1].Content)
	for _, want := range []string{
		"LLM-MARKER-摘要", "[changed paths]", "changed.txt",
		"[todo state]", "- [in_progress] finish summary verification",
	} {
		if !strings.Contains(digest, want) {
			t.Fatalf("compacted digest missing %q:\n%s", want, digest)
		}
	}
	if wc.LastPromptTokens <= 0 {
		t.Fatalf("compacted lastPromptTokens = %d", wc.LastPromptTokens)
	}

	// Restart: close and reload the task JSONL, then validate and resume.
	dataDir := env.st.CanonicalDataDir()
	env.sup.Shutdown()
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}
	restarted, err := store.Open(dataDir)
	if err != nil {
		t.Fatalf("reopen store: %v", err)
	}
	env.st = restarted
	t.Cleanup(func() { _ = restarted.Close() })
	rec2, err := restarted.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	wc2, err := restarted.GetWorkerContext(env.id)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.ValidateWorkerContext(rec2, wc2); err != nil {
		t.Fatalf("restarted compacted context invalid: %v", err)
	}
	if rec2.ContextThresholdPercent != config.DefaultContextCompactionPercent {
		t.Fatalf("default frozen threshold = %d", rec2.ContextThresholdPercent)
	}

	var recoveredReqs []provider.Request
	recoverStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if contentTypeSummarizerRequest(req) {
			return provider.Result{Message: provider.Message{Role: "assistant"}}, nil
		}
		mu.Lock()
		recoveredReqs = append(recoveredReqs, req)
		mu.Unlock()
		return finalResult("recovered after restart", "stop"), nil
	})
	recoverEnv(t, env, recoverStreamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after summary recovery")
	if done.Result != "recovered after restart" || done.Error != "" {
		t.Fatalf("recovered worker = %+v", done)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(recoveredReqs) != 1 {
		t.Fatalf("recovered normal requests = %d, want 1", len(recoveredReqs))
	}
	msgs := recoveredReqs[0].Messages
	if len(msgs) < 2 || !strings.HasPrefix(msgs[1].Content, compactionNote) ||
		!strings.Contains(msgs[1].Content, "LLM-MARKER-摘要") ||
		!strings.Contains(msgs[1].Content, "changed.txt") {
		t.Fatalf("recovered request lost summary: %+v", msgs)
	}
}

func TestLengthCompactionFallsBackAndUpdatesContextTokensImmediately(t *testing.T) {
	var mu sync.Mutex
	var normalReqs []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if contentTypeSummarizerRequest(req) {
			// Summarizer unavailable: empty content forces the local fallback.
			return provider.Result{Message: provider.Message{Role: "assistant", Content: ""}}, nil
		}
		mu.Lock()
		normalReqs = append(normalReqs, req)
		n := len(normalReqs)
		mu.Unlock()
		switch n {
		case 1:
			res := toolResult("call-write", "write", map[string]any{
				"path": "fallback.txt", "content": strings.Repeat("y", 25000),
			}, "tool_calls")
			res.Usage = provider.Usage{Reported: true, PromptTokens: 1000, CompletionTokens: 10}
			return res, nil
		case 2:
			return toolResult("call-truncated", "write", map[string]any{
				"path": "never.txt", "content": "bad\n",
			}, "length"), nil
		default:
			return finalResult("unexpected extra call", "stop"), nil
		}
	})
	env := newAgentEnv(t, streamer, "fallback compaction", config.DefaultLimits())
	env.sup.testCrash = func(stage string) bool { return stage == "context_compacted" }
	env.start()
	waitRuntimeGone(t, env.sup)
	mu.Lock()
	if len(normalReqs) != 2 {
		t.Fatalf("normal requests before crash = %d, want 2", len(normalReqs))
	}
	mu.Unlock()

	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	wc, err := env.st.GetWorkerContext(env.id)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.ValidateWorkerContext(rec, wc); err != nil {
		t.Fatalf("fallback compacted context invalid: %v", err)
	}
	digest := priorDigest(wc.Messages[1].Content)
	for _, want := range []string{
		"[changed paths]", "fallback.txt", "[todo state]",
		"[key decisions]", "[conversation]",
	} {
		if !strings.Contains(digest, want) {
			t.Fatalf("local fallback digest missing %q:\n%s", want, digest)
		}
	}
	if wc.LastPromptTokens <= 0 || wc.LastPromptTokens == 1000 {
		t.Fatalf("compacted lastPromptTokens = %d, want fresh estimate", wc.LastPromptTokens)
	}
	summary := rec.Summary(time.Now().UTC())
	if summary.Usage.ContextTokens == nil || *summary.Usage.ContextTokens != wc.LastPromptTokens ||
		*summary.Usage.ContextTokens == 1000 {
		t.Fatalf("summary contextTokens = %v, want compacted estimate %d", summary.Usage.ContextTokens, wc.LastPromptTokens)
	}

	var recoveredReqs []provider.Request
	recoverStreamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		if contentTypeSummarizerRequest(req) {
			return provider.Result{Message: provider.Message{Role: "assistant"}}, nil
		}
		mu.Lock()
		recoveredReqs = append(recoveredReqs, req)
		mu.Unlock()
		res := finalResult("recovered after fallback", "stop")
		res.Usage = provider.Usage{Reported: true, PromptTokens: 777, CompletionTokens: 5}
		return res, nil
	})
	recoverEnv(t, env, recoverStreamer)
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after fallback recovery")
	if done.Result != "recovered after fallback" || done.Error != "" {
		t.Fatalf("recovered worker = %+v", done)
	}
	mu.Lock()
	if len(recoveredReqs) != 1 {
		mu.Unlock()
		t.Fatalf("recovered normal requests = %d, want 1", len(recoveredReqs))
	}
	msgs := recoveredReqs[0].Messages
	mu.Unlock()
	if len(msgs) < 2 || !strings.HasPrefix(msgs[1].Content, compactionNote) ||
		!strings.Contains(msgs[1].Content, "[key decisions]") ||
		!strings.Contains(msgs[1].Content, "fallback.txt") {
		t.Fatalf("recovered request lost local digest: %+v", msgs)
	}
	recAfter, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	after := recAfter.Summary(time.Now().UTC())
	if after.Usage.ContextTokens == nil || *after.Usage.ContextTokens != 777 {
		t.Fatalf("summary contextTokens after real usage = %v, want 777", after.Usage.ContextTokens)
	}
}
