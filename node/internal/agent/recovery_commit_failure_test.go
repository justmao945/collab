package agent

import (
	"context"
	"errors"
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
)

func TestRecoveryMutatingToolResultCommitFailureInterruptedUnknown(t *testing.T) {
	var calls int32
	originalErr := errors.New("simulated post-mutation commit failure: database is locked")
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return toolResult("call-1", "bash", map[string]any{"command": "printf x >> marker.txt"}, "tool_calls"), nil
	})
	env := newAgentEnv(t, streamer, "mutate then commit fails", config.DefaultLimits())
	var logMu sync.Mutex
	var logs []string
	env.sup.logf = func(level, source, message string) {
		logMu.Lock()
		logs = append(logs, message)
		logMu.Unlock()
	}
	env.sup.testCommitResultError = func() error { return originalErr }
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "interrupted" }, "interrupted after result commit failure")
	waitRuntimeGone(t, env.sup)
	if done.Result != "" || done.Error != model.UnknownToolError("bash") {
		t.Fatalf("worker = %+v, want explicit unknown-side-effects interruption", done)
	}
	if !strings.Contains(done.Error, "unknown side effects") ||
		strings.Contains(done.Error, originalErr.Error()) ||
		strings.Contains(done.Error, "marker.txt") {
		t.Fatalf("public error leaked details or lost unknown-side-effects reason: %q", done.Error)
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1 (no automatic retry)", calls)
	}
	if got := readFileString(t, filepath.Join(env.root, "marker.txt")); got != "x" {
		t.Fatalf("mutation side effect = %q, want exactly one x", got)
	}
	logMu.Lock()
	logText := strings.Join(logs, "\n")
	logMu.Unlock()
	if !strings.Contains(logText, originalErr.Error()) || strings.Contains(logText, "marker.txt") {
		t.Fatalf("logs should retain original error safely without tool output: %q", logText)
	}
	if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("interrupted worker context not cleaned: %v", err)
	}
	changed, err := env.st.PlanWorkerRecovery(time.Now())
	if err != nil || len(changed) != 0 {
		t.Fatalf("plan after interruption = %+v err=%v", changed, err)
	}
	sup2 := NewSupervisor(env.st, streamer, func() config.Settings { return env.settings }, nil)
	env.sup = sup2
	if err := sup2.Recover(); err != nil {
		t.Fatalf("Recover: %v", err)
	}
	time.Sleep(150 * time.Millisecond)
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls after recovery = %d, want 1 (no retry)", calls)
	}
	if got := readFileString(t, filepath.Join(env.root, "marker.txt")); got != "x" {
		t.Fatalf("mutation was replayed after recovery: %q", got)
	}
	rec, err := env.st.GetWorker(env.id)
	if err != nil || rec.Status != "interrupted" || rec.Result != "" {
		t.Fatalf("worker after recovery = %+v err=%v", rec.Worker, err)
	}
}

func TestReadOnlyToolResultCommitFailureStillFailsVisibly(t *testing.T) {
	var calls int32
	streamer := streamFunc(func(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
		atomic.AddInt32(&calls, 1)
		return toolResult("call-read", "read", map[string]any{"path": "data.txt"}, "tool_calls"), nil
	})
	env := newAgentEnv(t, streamer, "read commit fails", config.DefaultLimits())
	if err := os.WriteFile(filepath.Join(env.root, "data.txt"), []byte("hello"), 0o600); err != nil {
		t.Fatal(err)
	}
	originalErr := errors.New("simulated read result commit failure")
	env.sup.testCommitResultError = func() error { return originalErr }
	env.start()
	done := env.wait(func(w model.Worker) bool { return w.Status == "failed" }, "failed after read-only result commit failure")
	waitRuntimeGone(t, env.sup)
	if !strings.Contains(done.Error, originalErr.Error()) || strings.Contains(done.Error, "unknown side effects") {
		t.Fatalf("read-only commit failure error = %q", done.Error)
	}
	if atomic.LoadInt32(&calls) != 1 {
		t.Fatalf("provider calls = %d, want 1", calls)
	}
	if _, err := env.st.GetWorkerContext(env.id); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("failed worker context not cleaned: %v", err)
	}
}
