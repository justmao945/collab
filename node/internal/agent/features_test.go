package agent

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

func newCustomAgentEnv(t *testing.T, streamer provider.Streamer, brief, providerID, modelID string) *agentEnv {
	t.Helper()
	base := t.TempDir()
	root := filepath.Join(base, "project")
	if err := os.MkdirAll(root, 0o755); err != nil {
		t.Fatal(err)
	}
	dataDir := filepath.Join(base, "data")
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: "feature-node", NodeName: "feature test",
		Listen:       "127.0.0.1:7443",
		Projects:     []config.ProjectConfig{{ID: "proj", Root: root}},
		ProviderKeys: map[string]string{"opencode-go": "fake-opencode", "kimi-code": "fake-kimi"},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	rawCfg, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(rawCfg, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{Name: "feature test", Limits: config.DefaultLimits()}
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "worker-1", ProjectID: "proj", ProfileID: "profile", ProfileRevision: 1,
			Name: "Worker", Title: "Feature task", ModelAlias: "m", ModelName: "Model", Effort: "high",
			Brief: brief, Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: root, ProfileName: "Profile",
		ProfilePrompt: "Be exact.", SessionID: "session-1", Provider: providerID, ModelID: modelID,
	}
	env := &agentEnv{t: t, st: st, root: root, settings: settings, id: rec.ID}
	if err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	env.sup = NewSupervisor(st, streamer, func() config.Settings { return settings }, nil)
	t.Cleanup(func() {
		env.sup.Shutdown()
		_ = st.Close()
	})
	return env
}

func TestTodoWritePersistsSummaryAndStats(t *testing.T) {
	var mu sync.Mutex
	var requests []provider.Request
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		mu.Lock()
		requests = append(requests, req)
		n := len(requests)
		mu.Unlock()
		if n == 1 {
			return toolResult("call-todo", "todo", map[string]any{
				"action": "write",
				"items": []map[string]any{
					{"content": "first step", "status": "completed"},
					{"content": "implement feature", "status": "in_progress"},
					{"content": "verify", "status": "pending"},
				},
			}, "tool_calls"), nil
		}
		return finalResult("todo done", "stop"), nil
	})
	env := newAgentEnv(t, streamer, "multi-step brief", config.DefaultLimits())
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after todo")
	if done.Result != "todo done" || done.Error != "" {
		t.Fatalf("worker = %+v", done)
	}
	if len(done.Todos) != 3 || done.Todos[1].Content != "implement feature" {
		t.Fatalf("worker todos = %+v", done.Todos)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(requests) != 2 {
		t.Fatalf("requests = %d", len(requests))
	}
	found := false
	for _, m := range requests[1].Messages {
		if m.Role == "tool" && m.ToolCallID == "call-todo" {
			found = true
			if !strings.Contains(m.Content, "implement feature") || !strings.Contains(m.Content, "inProgress") {
				t.Fatalf("todo tool result = %q", m.Content)
			}
		}
	}
	if !found {
		t.Fatal("todo result missing from second request")
	}
	stored, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	summary := stored.Summary(time.Now().UTC())
	if summary.TodoCounts.Pending != 1 || summary.TodoCounts.InProgress != 1 || summary.TodoCounts.Completed != 1 || summary.CurrentTodo != "implement feature" {
		t.Fatalf("todo summary = %+v current=%q", summary.TodoCounts, summary.CurrentTodo)
	}
	if summary.Retries != 0 || summary.FailureClass != "" || summary.CostUsd <= 0 {
		t.Fatalf("summary stats = %+v", summary)
	}
	if summary.ToolLatencyMs.Max < 0 || len(stored.UsageState.ToolLatencyMs) == 0 {
		t.Fatalf("tool latency not recorded: %+v", summary.ToolLatencyMs)
	}
	raw, err := os.ReadFile(filepath.Join(env.st.CanonicalDataDir(), "tasks", env.id+".jsonl"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), `"todos"`) || !strings.Contains(string(raw), "implement feature") {
		t.Fatalf("task file missing worker todos: %s", raw)
	}
}

func TestProviderRetryStatsFailureClassAndCheckpointGuard(t *testing.T) {
	t.Run("retry then success counts retries", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return provider.Result{}, &provider.Error{Status: 429, Message: "slow down", Class: provider.ClassRateLimited, RetryAfter: 5 * time.Millisecond}
			}
			return finalResult("recovered", "stop"), nil
		})
		env := newAgentEnv(t, streamer, "retry me", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after retry")
		if done.Result != "recovered" || atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("worker=%+v calls=%d", done, calls)
		}
		summary := doneSummary(t, env)
		if summary.Retries != 1 || summary.FailureClass != "" || summary.Status != "idle" {
			t.Fatalf("summary = %+v", summary)
		}
	})

	t.Run("exhausted failure records server_error class", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			atomic.AddInt32(&calls, 1)
			return provider.Result{}, &provider.Error{Status: 503, Message: "down", RetryAfter: time.Millisecond}
		})
		env := newAgentEnv(t, streamer, "always down", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed after retries")
		if atomic.LoadInt32(&calls) != provider.MaxRetryAttempts {
			t.Fatalf("calls = %d, want %d", calls, provider.MaxRetryAttempts)
		}
		if !strings.Contains(done.Error, "server_error") {
			t.Fatalf("bounded error = %q", done.Error)
		}
		summary := doneSummary(t, env)
		if summary.FailureClass != "server_error" || summary.Retries != provider.MaxRetryAttempts-1 {
			t.Fatalf("summary = %+v", summary)
		}
	})

	t.Run("no retry after persisted assistant checkpoint", func(t *testing.T) {
		var calls int32
		streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
			if atomic.AddInt32(&calls, 1) == 1 {
				return toolResult("call-read", "read", map[string]any{"path": "missing.txt"}, "tool_calls"), nil
			}
			return provider.Result{}, &provider.Error{Status: 429, Message: "limited", Class: provider.ClassRateLimited, RetryAfter: time.Millisecond}
		})
		env := newAgentEnv(t, streamer, "checkpoint guard", config.DefaultLimits())
		env.start()
		done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed without retry")
		if atomic.LoadInt32(&calls) != 2 {
			t.Fatalf("calls = %d, want 2 (no retry after checkpoint)", calls)
		}
		summary := doneSummary(t, env)
		if summary.Retries != 0 || summary.FailureClass != "rate_limited" {
			t.Fatalf("summary = %+v err=%s", summary, done.Error)
		}
	})
}

func doneSummary(t *testing.T, env *agentEnv) model.WorkerSummary {
	t.Helper()
	rec, err := env.st.GetWorker(env.id)
	if err != nil {
		t.Fatal(err)
	}
	return rec.Summary(time.Now().UTC())
}

func testPNGBytes(t *testing.T) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 60, 30))
	for y := range 30 {
		for x := range 60 {
			img.Set(x, y, color.RGBA{uint8(x), uint8(y), 128, 255})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestImageReadHydratesRejectsAndDrops(t *testing.T) {
	raw := testPNGBytes(t)
	sum := sha256.Sum256(raw)
	digest := hex.EncodeToString(sum[:])
	var calls int32
	var sawImage atomic.Bool
	var sawDrop atomic.Bool
	var persistedOK atomic.Bool
	var taskPath string
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		n := atomic.AddInt32(&calls, 1)
		switch n {
		case 1:
			return toolResult("call-img", "read", map[string]any{"path": "pic.png"}, "tool_calls"), nil
		case 2:
			for _, m := range req.Messages {
				if m.Role == "tool" && m.ToolCallID == "call-img" {
					if len(m.Images) == 1 && m.Images[0].Type == "image" && m.Images[0].Data != "" {
						if data, err := base64.StdEncoding.DecodeString(m.Images[0].Data); err == nil && len(data) > 0 {
							sawImage.Store(true)
						}
					}
				}
			}
			if fileRaw, err := os.ReadFile(taskPath); err == nil {
				text := string(fileRaw)
				if strings.Contains(text, "image_ref") && strings.Contains(text, digest) &&
					!strings.Contains(text, base64.StdEncoding.EncodeToString(raw[:16])) {
					persistedOK.Store(true)
				}
			}
			return provider.Result{}, &provider.Error{Status: 400, Message: "image input not supported", Class: provider.ClassInvalidRequest}
		default:
			for _, m := range req.Messages {
				if m.Role == "tool" && m.ToolCallID == "call-img" && len(m.Images) == 0 {
					sawDrop.Store(true)
				}
			}
			return finalResult("image done", "stop"), nil
		}
	})
	env := newCustomAgentEnv(t, streamer, "inspect image", "kimi-code", "k3.1-pro")
	taskPath = filepath.Join(env.st.CanonicalDataDir(), "tasks", env.id+".jsonl")
	if err := os.WriteFile(filepath.Join(env.root, "pic.png"), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "idle" }, "idle after image drop")
	if done.Result != "image done" || done.Error != "" {
		t.Fatalf("worker = %+v", done)
	}
	if !sawImage.Load() {
		t.Fatal("vision request did not hydrate image part")
	}
	if !sawDrop.Load() {
		t.Fatal("image-drop retry did not remove image parts")
	}
	if !persistedOK.Load() {
		t.Fatal("task JSONL did not persist image_ref placeholder + sha256")
	}
	if atomic.LoadInt32(&calls) != 3 {
		t.Fatalf("calls = %d, want 3 (read round, rejected image round, no-image retry)", calls)
	}
	summary := doneSummary(t, env)
	if !summary.ImagesDropped || summary.Retries < 1 {
		t.Fatalf("summary = %+v", summary)
	}
}

func TestImageRequestMessagesMissingOnResumeNote(t *testing.T) {
	root := t.TempDir()
	raw := testPNGBytes(t)
	if err := os.WriteFile(filepath.Join(root, "pic.png"), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	reg, err := tools.NewWithOptions(root, tools.DefaultLimits(), tools.Options{Vision: true})
	if err != nil {
		t.Fatal(err)
	}
	defer reg.Close()
	readOut := reg.Run(context.Background(), "read", json.RawMessage(`{"path":"pic.png"}`))
	if !strings.Contains(readOut.Content, `"image_ref"`) {
		t.Fatalf("read placeholder = %s", readOut.Content)
	}
	spec, _ := provider.Lookup("kimi-code", "k3.1-pro")
	setup := &workerSetup{root: root, spec: spec, registry: reg}
	a := &workerRuntime{}
	mc := &modelContext{Messages: []provider.Message{{Role: "tool", ToolCallID: "c1", Content: readOut.Content}}}
	msgs, had := a.buildRequestMessages(mc, setup, false)
	if !had || len(msgs[0].Images) != 1 || msgs[0].Images[0].Type != "image" {
		t.Fatalf("hydrated messages = %+v had=%v", msgs, had)
	}
	// Non-vision models never hydrate.
	noVision := *setup
	noVision.spec.Vision = false
	msgs, had = a.buildRequestMessages(mc, &noVision, false)
	if had || len(msgs[0].Images) != 0 {
		t.Fatalf("non-vision hydrated images: %+v", msgs)
	}
	// Missing image on resume becomes a bounded text note.
	if err := os.Remove(filepath.Join(root, "pic.png")); err != nil {
		t.Fatal(err)
	}
	msgs, had = a.buildRequestMessages(mc, setup, false)
	if had || len(msgs[0].Images) != 0 || !strings.Contains(msgs[0].Content, "image unavailable on resume") {
		t.Fatalf("missing image messages = %+v had=%v", msgs, had)
	}
}

func TestCompactionCalibrationShrinkAndStructuredDigest(t *testing.T) {
	mc := &modelContext{Messages: []provider.Message{
		{Role: "system", Content: "sys"},
		{Role: "user", Content: strings.Repeat("x", 3000)},
	}}
	mc.Calibrate(6000, 1000)
	if mc.CharsPerToken != 6 {
		t.Fatalf("ratio = %v, want 6", mc.CharsPerToken)
	}
	estHigh := mc.EstimateTokens(nil)
	mc.Calibrate(1000, 1000)
	if mc.CharsPerToken != 2 {
		t.Fatalf("ratio = %v, want 2", mc.CharsPerToken)
	}
	estLow := mc.EstimateTokens(nil)
	if estLow <= estHigh {
		t.Fatalf("estimate did not use calibrated ratio: high=%d low=%d", estHigh, estLow)
	}
	mc.Calibrate(1_000_000, 1)
	if mc.CharsPerToken != 6 {
		t.Fatalf("ratio not clamped high: %v", mc.CharsPerToken)
	}
	mc.Calibrate(1, 1_000_000)
	if mc.CharsPerToken != 2 {
		t.Fatalf("ratio not clamped low: %v", mc.CharsPerToken)
	}
	// addAssistant calibrates from the measured prompt chars and reported usage.
	mc.lastPromptChars = 3000
	mc.addAssistant(provider.Result{
		Message: provider.Message{Role: "assistant", Content: "ok"},
		Usage:   provider.Usage{Reported: true, PromptTokens: 1000, CompletionTokens: 1},
	})
	if mc.CharsPerToken != 3 || mc.LastPromptTokens != 1000 {
		t.Fatalf("calibrated ratio=%v tokens=%d", mc.CharsPerToken, mc.LastPromptTokens)
	}

	// Old >16 KiB tool results shrink; results within the last 3 rounds stay.
	big := "OLD-" + strings.Repeat("y", 20<<10)
	msgs := []provider.Message{
		{Role: "system", Content: "sys"},
		{Role: "user", Content: "brief"},
	}
	for i := range 4 {
		id := "call-" + string(rune('a'+i))
		msgs = append(msgs, provider.Message{Role: "assistant", ToolCalls: []provider.ToolCall{{
			ID: id, Type: "function", Function: provider.ToolCallFunction{Name: "read", Arguments: `{}`},
		}}})
		content := "recent " + strings.Repeat("z", 200)
		if i == 0 || i == 3 {
			content = big
		}
		msgs = append(msgs, provider.Message{Role: "tool", ToolCallID: id, Content: content})
	}
	shrink := &modelContext{Messages: msgs}
	if !shrink.ShrinkOldToolResults() {
		t.Fatal("expected old oversized result to shrink")
	}
	if !strings.Contains(shrink.Messages[3].Content, "[older result truncated]") || len(shrink.Messages[3].Content) > (2<<10)+64 {
		t.Fatalf("old result not stubbed: len=%d", len(shrink.Messages[3].Content))
	}
	if len(shrink.Messages[len(shrink.Messages)-1].Content) < 20<<10 {
		t.Fatalf("recent result was shrunk: len=%d", len(shrink.Messages[len(shrink.Messages)-1].Content))
	}
	if shrink.ShrinkOldToolResults() {
		t.Fatal("second shrink reported a change")
	}

	// Structured compaction preserves changed paths, todos, decisions, and the
	// last tool results' first 2 KiB.
	toolContent := "RESULT-" + strings.Repeat("q", 3000)
	structured := &modelContext{
		ChangedPaths: []string{"a.go", "b.txt"},
		Todos:        []model.WorkerTodo{{Content: "implement feature", Status: "in_progress"}},
		Messages: []provider.Message{
			{Role: "system", Content: "sys"},
			{Role: "user", Content: strings.Repeat("old dialogue ", 400)},
			{Role: "assistant", Content: "Decision: use approach alpha"},
			{Role: "assistant", ToolCalls: []provider.ToolCall{{ID: "c1", Type: "function", Function: provider.ToolCallFunction{Name: "read", Arguments: `{}`}}}},
			{Role: "tool", ToolCallID: "c1", Content: toolContent},
			{Role: "assistant", Content: "recent reply"},
			{Role: "assistant", Content: strings.Repeat("r", 21_000)},
		},
	}
	if !structured.Compact(true) {
		t.Fatal("structured compaction did not run")
	}
	if !strings.HasPrefix(structured.Messages[1].Content, compactionNote) {
		t.Fatalf("digest message = %q", structured.Messages[1].Content)
	}
	digest := structured.Messages[1].Content
	for _, want := range []string{"a.go", "b.txt", "implement feature", "use approach alpha", "RESULT-", "recent reply"} {
		if !strings.Contains(digest, want) {
			t.Fatalf("structured digest missing %q:\n%s", want, digest)
		}
	}
	if !strings.Contains(digest, strings.Repeat("q", 2040)) {
		t.Fatal("digest lost last tool result prefix")
	}
	if len(digest)-len(compactionMessage("")) > 2*maxDigestChars {
		t.Fatalf("digest unexpectedly large: %d", len(digest))
	}
}

func TestErrorClassificationHelpers(t *testing.T) {
	if !isImageRejection(&provider.Error{Status: 400, Message: "bad image"}) {
		t.Fatal("400 provider error not treated as image rejection")
	}
	if isImageRejection(&provider.Error{Status: 429, Message: "rate"}) {
		t.Fatal("429 treated as image rejection")
	}
	if !isImageRejection(errors.New("image input unsupported")) {
		t.Fatal("unsupported image text not recognized")
	}
	if provider.FailureClass(errors.New("plain failure")) != provider.ClassProtocol {
		t.Fatal("plain failure class is not protocol")
	}
}
