package agent

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/model"
	"collab/node/internal/store"
)

func shellQuote(s string) string {
	return "'" + strings.ReplaceAll(s, "'", "'\\''") + "'"
}

func TestOmpTailBufferKeepsLastBytes(t *testing.T) {
	b := newTailBuffer(8)
	_, _ = b.Write([]byte("abcdefghij"))
	if got := b.String(); got != "cdefghij" {
		t.Fatalf("tail after first write = %q", got)
	}
	_, _ = b.Write([]byte("1234567890"))
	if got := b.String(); got != "34567890" {
		t.Fatalf("tail after overflowing write = %q", got)
	}
	_, _ = b.Write([]byte("0123456789abcdef"))
	if got := b.String(); got != "89abcdef" {
		t.Fatalf("tail after large write = %q", got)
	}
}

func writeFakeOmpScript(t *testing.T) string {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	script := "#!/bin/sh\nGO_WANT_HELPER_PROCESS=1 exec " + shellQuote(exe) +
		" -test.run=TestOmpHelperProcess -- \"$@\"\n"
	path := filepath.Join(t.TempDir(), "fake-omp")
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

type ompAgentEnv struct {
	t        *testing.T
	st       *store.Store
	sup      *Supervisor
	root     string
	dataDir  string
	settings config.Settings
	fakePath string
	logMu    sync.Mutex
	logs     []string
}

func newOmpAgentEnv(t *testing.T) *ompAgentEnv {
	t.Helper()
	base := t.TempDir()
	root := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(root, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	dataDir := filepath.Join(base, "data")
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	fakePath := writeFakeOmpScript(t)
	t.Setenv("OPENCODE_GO_API_KEY", "fake-env-provider-key")
	ompCfg := &config.OmpConfig{Path: fakePath, Model: "test-model", Thinking: "high"}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: "omp-test-node", NodeName: "omp test",
		Listen:       "127.0.0.1:7443",
		Projects:     []config.ProjectConfig{{ID: "proj", Root: root}},
		ProviderKeys: map[string]string{"opencode-go": "fake-opencode", "kimi-code": "fake-kimi"},
		Omp:          ompCfg,
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	rawCfg, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(rawCfg, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	limits := config.DefaultLimits()
	limits.AbortGraceSeconds = 1
	settings := config.Settings{Name: "omp test", Limits: limits, Omp: ompCfg}
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	env := &ompAgentEnv{
		t: t, st: st, root: root, dataDir: dataDir,
		settings: settings, fakePath: fakePath,
	}
	env.sup = NewSupervisor(st, nil, func() config.Settings { return settings }, env.logf)
	t.Cleanup(func() {
		env.sup.Shutdown()
		_ = st.Close()
	})
	return env
}

func (e *ompAgentEnv) logf(level, source, message string) {
	e.logMu.Lock()
	defer e.logMu.Unlock()
	e.logs = append(e.logs, level+" "+source+" "+message)
}

func ompGoodDef(settings config.Settings) config.AgentDef {
	def, _ := config.FindAgent(config.ResolveAgents(settings.Agents, settings.Omp), "omp-good")
	return def
}

func (e *ompAgentEnv) addOmpWorker(id, brief string) model.WorkerRecord {
	e.t.Helper()
	now := time.Now().UTC().Format(time.RFC3339Nano)
	def := ompGoodDef(e.settings)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: id, ProjectID: "proj", ProfileID: def.ID, ProfileRevision: def.Revision,
			Name: id, Title: "OMP runtime task", ModelAlias: def.ModelAlias, ModelName: def.ModelName, Effort: def.Effort,
			Brief: brief, Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: e.root, ProfileName: def.Name,
		ProfilePrompt: def.Prompt, SessionID: idgen.UUID(),
		Executor: "omp", Provider: "omp", ModelID: def.ModelID,
	}
	if err := e.st.CreateWorker(&rec); err != nil {
		e.t.Fatal(err)
	}
	return rec
}

func (e *ompAgentEnv) waitWorker(id string, pred func(model.Worker) bool, what string) model.Worker {
	e.t.Helper()
	deadline := time.Now().Add(8 * time.Second)
	var last model.Worker
	for time.Now().Before(deadline) {
		rec, err := e.st.GetWorker(id)
		if err != nil {
			e.t.Fatal(err)
		}
		last = rec.Worker
		if pred(last) {
			return last
		}
		time.Sleep(10 * time.Millisecond)
	}
	e.t.Fatalf("timed out waiting for %s; last=%+v", what, last)
	return last
}

func (e *ompAgentEnv) waitForFile(path string) string {
	e.t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if raw, err := os.ReadFile(path); err == nil {
			return string(raw)
		}
		time.Sleep(10 * time.Millisecond)
	}
	e.t.Fatalf("marker file %s did not appear", path)
	return ""
}

func (e *ompAgentEnv) waitForLog(substr string) {
	e.t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		e.logMu.Lock()
		for _, line := range e.logs {
			if strings.Contains(line, substr) {
				e.logMu.Unlock()
				return
			}
		}
		e.logMu.Unlock()
		time.Sleep(10 * time.Millisecond)
	}
	e.t.Fatalf("log did not contain %q: %v", substr, e.logsCopy())
}

func (e *ompAgentEnv) logsCopy() []string {
	e.logMu.Lock()
	defer e.logMu.Unlock()
	return append([]string{}, e.logs...)
}

func (e *ompAgentEnv) readInvocation() fakeOmpInvocation {
	e.t.Helper()
	dir := filepath.Join(e.dataDir, "omp-sessions")
	entries, err := os.ReadDir(dir)
	if err != nil {
		e.t.Fatal(err)
	}
	for _, entry := range entries {
		if !strings.HasPrefix(entry.Name(), "invocation-") {
			continue
		}
		raw, err := os.ReadFile(filepath.Join(dir, entry.Name()))
		if err != nil {
			e.t.Fatal(err)
		}
		var inv fakeOmpInvocation
		if err := json.Unmarshal(raw, &inv); err != nil {
			e.t.Fatal(err)
		}
		return inv
	}
	e.t.Fatal("no fake omp invocation file")
	return fakeOmpInvocation{}
}

func TestOmpNormalCompletionStateUsageEffectsAndLaunch(t *testing.T) {
	env := newOmpAgentEnv(t)
	rec := env.addOmpWorker("omp-normal", "normal brief")
	env.sup.Start(rec.ID)
	done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "idle" }, "omp idle")
	if done.Result != ompResult || done.Turn != 1 || done.Error != "" || done.CurrentActivity != "" {
		t.Fatalf("omp normal result = %+v", done)
	}
	if len(done.ChangedPaths) != 2 || done.ChangedPaths[0] != "src/main.go" || done.ChangedPaths[1] != "src/new.go" {
		t.Fatalf("changed paths = %v", done.ChangedPaths)
	}
	if len(done.TestEvidence) != 1 || done.TestEvidence[0] != "go test ./... (exit 0)" {
		t.Fatalf("test evidence = %v", done.TestEvidence)
	}
	if done.Usage.Requests == nil || *done.Usage.Requests != 1 ||
		done.Usage.Input == nil || *done.Usage.Input != 120 ||
		done.Usage.Output == nil || *done.Usage.Output != 12 ||
		done.Usage.Cache == nil || *done.Usage.Cache != 30 ||
		done.Usage.Context == nil || *done.Usage.Context != 777 ||
		done.Usage.OutputRate == nil || *done.Usage.OutputRate <= 0 {
		t.Fatalf("omp usage = %+v", done.Usage)
	}
	stored, err := env.st.GetWorker(rec.ID)
	if err != nil {
		t.Fatal(err)
	}
	if stored.ContextWindow != 1048576 || stored.UsageState.UsageRounds != 1 || stored.UsageState.ReportedRounds != 1 {
		t.Fatalf("stored worker = %+v", stored)
	}
	if _, err := env.st.GetWorkerContext(rec.ID); !errors.Is(err, store.ErrNotFound) {
		t.Fatalf("terminal omp context not cleaned: %v", err)
	}
	if raw, err := os.ReadFile(filepath.Join(env.root, "omp-ui-denied")); err != nil || string(raw) != "cancelled" {
		t.Fatalf("extension UI deny marker = %q err=%v", raw, err)
	}
	env.waitForLog("omp stderr:")
	env.waitForLog("omp extension UI request denied")
	for _, line := range env.logsCopy() {
		for _, secret := range []string{"sk-secret-title-123", "sk-secret-stderr-55555"} {
			if strings.Contains(line, secret) {
				t.Fatalf("diagnostic log leaked %q: %s", secret, line)
			}
		}
	}
	summary, _ := json.Marshal(stored.Summary(time.Now().UTC()))
	if strings.Contains(string(summary), "sk-secret-stderr-55555") || strings.Contains(string(summary), ompResult) {
		t.Fatalf("public summary leaked omp internals: %s", summary)
	}
	// Verify launch flags, env allowlist, session dir mode, and UUID casing.
	dir := filepath.Join(env.dataDir, "omp-sessions")
	info, err := os.Lstat(dir)
	if err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("omp-sessions mode = %v err=%v", info, err)
	}
	inv := env.readInvocation()
	if inv.SessionID != strings.ToLower(rec.SessionID) || len(inv.SessionID) != 36 {
		t.Fatalf("session id = %q want lowercase %q", inv.SessionID, rec.SessionID)
	}
	if verifier, err := config.ResolveOmpBinary(env.settings.Omp); err != nil || verifier == "" {
		t.Fatalf("fake omp did not resolve: %v", err)
	}
	def := ompGoodDef(env.settings)
	wantArgs := []string{
		"--mode", "rpc", "--no-ui", "--cwd", env.root,
		"--session-id", strings.ToLower(rec.SessionID), "--session-dir", dir,
		"--model", "test-model", "--thinking", "high",
		"--append-system-prompt", def.Prompt,
	}
	if len(inv.Args) != len(wantArgs) {
		t.Fatalf("omp args = %v want %v", inv.Args, wantArgs)
	}
	for i := range wantArgs {
		if inv.Args[i] != wantArgs[i] {
			t.Fatalf("omp arg %d = %q want %q (all=%v)", i, inv.Args[i], wantArgs[i], inv.Args)
		}
	}
	for _, arg := range inv.Args {
		if arg == "--tools" || arg == "--no-tools" || arg == "--no-session" {
			t.Fatalf("unexpected launch arg %q in %v", arg, inv.Args)
		}
	}
	hasTermDumb := false
	for _, kv := range inv.Env {
		if kv == "TERM=dumb" {
			hasTermDumb = true
		}
		if strings.HasPrefix(kv, "OPENCODE_GO_API_KEY=") || strings.Contains(kv, "fake-env-provider-key") || strings.Contains(kv, "fake-opencode") {
			t.Fatalf("provider key entered omp child env: %q", kv)
		}
	}
	if !hasTermDumb {
		t.Fatalf("TERM=dumb missing from child env: %v", inv.Env)
	}
}

func TestOmpSteerDuringActiveRunAndWhenSettled(t *testing.T) {
	t.Run("active", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-steer-active", "WAIT_STEER brief")
		env.sup.Start(rec.ID)
		env.waitWorker(rec.ID, func(w model.Worker) bool {
			return w.Status == "running" && w.CurrentActivity == "Responding"
		}, "omp responding")
		worker, err := env.sup.Steer(context.Background(), rec.ID, "steer-1", "change plan")
		if err != nil || worker.ID != rec.ID {
			t.Fatalf("omp steer = %+v err=%v", worker, err)
		}
		done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "idle" }, "omp idle after steer")
		if done.Result != "omp after steer" || done.Turn != 1 {
			t.Fatalf("omp steered result = %+v", done)
		}
		if got := env.waitForFile(filepath.Join(env.root, "omp-steer-received")); got != "change plan" {
			t.Fatalf("steer marker = %q", got)
		}
		steers, err := env.st.ListWorkerSteers(rec.ID)
		if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
			t.Fatalf("steers = %+v err=%v", steers, err)
		}
	})
	t.Run("settled", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-steer-settled", "SETTLED_STEER brief")
		env.sup.Start(rec.ID)
		env.waitForFile(filepath.Join(env.root, "omp-awaiting-get-last"))
		worker, err := env.st.GetWorker(rec.ID)
		if err != nil || worker.Status != "running" {
			t.Fatalf("worker before settled steer = %+v err=%v", worker.Worker, err)
		}
		if _, err := env.sup.Steer(context.Background(), rec.ID, "steer-2", "second turn please"); err != nil {
			t.Fatalf("settled steer: %v", err)
		}
		done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "idle" }, "omp idle after settled steer")
		if done.Result != "second turn result" || done.Turn != 2 {
			t.Fatalf("settled steer worker = %+v", done)
		}
		steers, err := env.st.ListWorkerSteers(rec.ID)
		if err != nil || len(steers) != 1 || steers[0].AppliedAt == "" {
			t.Fatalf("steers = %+v err=%v", steers, err)
		}
	})
}

func TestOmpAbortErrorCrashShutdownAndRecovery(t *testing.T) {
	t.Run("abort", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-abort", "WAIT_ABORT brief")
		env.sup.Start(rec.ID)
		env.waitWorker(rec.ID, func(w model.Worker) bool {
			return w.Status == "running" && w.CurrentActivity == "Responding"
		}, "omp responding")
		start := time.Now()
		worker, err := env.sup.Abort(context.Background(), rec.ID)
		if err != nil || worker.Status != "cancelled" || worker.CurrentActivity != "" || worker.Result != "" {
			t.Fatalf("omp abort = %+v err=%v", worker, err)
		}
		if time.Since(start) > 4*time.Second {
			t.Fatalf("omp abort took too long: %v", time.Since(start))
		}
	})
	t.Run("error", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-error", "ERROR brief")
		env.sup.Start(rec.ID)
		done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "failed" }, "omp failed")
		if !strings.Contains(done.Error, "fake provider failed") || strings.Contains(done.Error, "sk-secret-token-9999") {
			t.Fatalf("omp error = %q", done.Error)
		}
		if len(done.Error) > 1001 || done.Result != "" || done.CurrentActivity != "" {
			t.Fatalf("omp error bounds = %+v", done)
		}
	})
	t.Run("crash", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-crash", "CRASH brief")
		env.sup.Start(rec.ID)
		done := env.waitWorker(rec.ID, func(w model.Worker) bool { return w.Status == "failed" }, "omp failed on crash")
		if done.Error != "omp exited (code 7)" {
			t.Fatalf("omp crash error = %q", done.Error)
		}
	})
	t.Run("shutdown", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		rec := env.addOmpWorker("omp-shutdown", "HOLD brief")
		env.sup.Start(rec.ID)
		env.waitWorker(rec.ID, func(w model.Worker) bool {
			return w.Status == "running" && w.CurrentActivity == "Responding"
		}, "omp responding")
		env.sup.Shutdown()
		stored, err := env.st.GetWorker(rec.ID)
		if err != nil {
			t.Fatal(err)
		}
		if stored.Status != "interrupted" || stored.Error != model.OmpShutdownInterruptedReason || stored.CurrentActivity != "" {
			t.Fatalf("omp shutdown worker = %+v", stored.Worker)
		}
		if _, err := env.st.GetWorkerContext(rec.ID); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("omp interrupted context not cleaned: %v", err)
		}
	})
	t.Run("recovery", func(t *testing.T) {
		env := newOmpAgentEnv(t)
		running := env.addOmpWorker("omp-recover-running", "CRASH brief")
		def := ompGoodDef(env.settings)
		started, err := env.st.StartWorker(&running, initialWorkerMessages(def.Prompt, running.Brief, ""))
		if err != nil || !started {
			t.Fatalf("StartWorker running omp = %v err=%v", started, err)
		}
		queued := env.addOmpWorker("omp-recover-queued", "normal queued brief")
		changed, err := env.st.PlanWorkerRecovery(time.Now())
		if err != nil {
			t.Fatal(err)
		}
		if len(changed) != 1 || changed[0].ID != running.ID || changed[0].Status != "interrupted" ||
			changed[0].Error != model.OmpRestartInterruptedReason {
			t.Fatalf("recovery changed = %+v", changed)
		}
		if _, err := env.st.GetWorkerContext(running.ID); !errors.Is(err, store.ErrNotFound) {
			t.Fatalf("interrupted omp context not cleaned: %v", err)
		}
		newSup := NewSupervisor(env.st, nil, func() config.Settings { return env.settings }, env.logf)
		env.sup = newSup
		if err := newSup.Recover(); err != nil {
			t.Fatal(err)
		}
		qdone := env.waitWorker(queued.ID, func(w model.Worker) bool { return w.Status == "idle" }, "queued omp idle after recovery")
		if qdone.Result != ompResult || qdone.Turn != 1 {
			t.Fatalf("queued recovered omp = %+v", qdone)
		}
		runningRec, err := env.st.GetWorker(running.ID)
		if err != nil || runningRec.Status != "interrupted" {
			t.Fatalf("interrupted omp revived = %+v err=%v", runningRec.Worker, err)
		}
		// The running omp session was never resumed: no second invocation.
		entries, _ := os.ReadDir(filepath.Join(env.dataDir, "omp-sessions"))
		invocations := 0
		for _, entry := range entries {
			if strings.HasPrefix(entry.Name(), "invocation-") {
				invocations++
			}
		}
		if invocations != 1 {
			t.Fatalf("omp invocations = %d, want 1 (queued only)", invocations)
		}
	})
}
