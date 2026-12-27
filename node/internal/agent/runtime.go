package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/redact"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

const (
	maxToolCallsPerRound = 32
	maxEvidence          = 20
	maxResultBytes       = 512 << 10
)

type workerRuntime struct {
	sup *Supervisor

	id     string
	ctx    context.Context
	cancel context.CancelFunc
	done   chan struct{}
	once   sync.Once

	mu           sync.Mutex
	rec          model.WorkerRecord
	aborting     bool
	shuttingDown bool
	finalized    bool
}

func newWorkerRuntime(sup *Supervisor, rec model.WorkerRecord) *workerRuntime {
	model.NormalizeWorker(&rec.Worker)
	ctx, cancel := context.WithCancel(context.Background())
	return &workerRuntime{
		sup:    sup,
		id:     rec.ID,
		ctx:    ctx,
		cancel: cancel,
		done:   make(chan struct{}),
		rec:    rec,
	}
}

func (a *workerRuntime) closeDone() {
	a.once.Do(func() { close(a.done) })
}

func (a *workerRuntime) snapshotLocked() model.Worker {
	w := a.rec.Worker
	w.ChangedPaths = append([]string(nil), a.rec.ChangedPaths...)
	w.TestEvidence = append([]string(nil), a.rec.TestEvidence...)
	model.NormalizeWorker(&w)
	return w
}

func (a *workerRuntime) log(level, message string) {
	a.sup.logf(level, "worker", a.id+": "+message)
}

func (a *workerRuntime) run() {
	defer a.closeDone()
	if a.sup.beforeStartHook != nil {
		a.sup.beforeStartHook()
	}
	a.mu.Lock()
	if a.finalized || a.aborting || a.rec.Status != "queued" {
		a.mu.Unlock()
		return
	}
	a.mu.Unlock()

	project, err := a.sup.st.GetProject(a.rec.ProjectID)
	if err != nil {
		a.finishFailed(fmt.Errorf("load project root: %w", err))
		return
	}
	info, err := os.Stat(project.Root)
	if err != nil || !info.IsDir() {
		if err == nil {
			err = errors.New("not a directory")
		}
		a.finishFailed(fmt.Errorf("project root: %w", err))
		return
	}
	spec, ok := provider.Lookup(a.rec.Provider, a.rec.ModelID)
	if !ok {
		a.finishFailed(fmt.Errorf("provider/model %s/%s is not supported by the native Worker runtime", a.rec.Provider, a.rec.ModelID))
		return
	}
	if _, err := provider.ResolveEffort(spec, a.rec.Effort); err != nil {
		a.finishFailed(err)
		return
	}
	if a.rec.ContextWindow <= 0 {
		a.rec.ContextWindow = spec.ContextWindow
	}
	settings := a.sup.settings()
	toolLimits := toolLimitsFromConfig(settings.Limits)
	registry, err := tools.New(project.Root, toolLimits)
	if err != nil {
		a.finishFailed(err)
		return
	}
	defer registry.Close()

	a.mu.Lock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "queued" {
		a.mu.Unlock()
		return
	}
	a.rec.CurrentActivity = "Thinking"
	a.rec.Turn++
	a.rec.Error = ""
	_, started, err := a.sup.st.StartWorker(&a.rec)
	if err != nil {
		a.mu.Unlock()
		a.finishFailed(fmt.Errorf("persist Worker start: %w", err))
		return
	}
	if !started {
		// Another path already cancelled or transitioned the durable row. Do
		// not write running state or invoke the provider from stale memory.
		a.finalized = true
		a.cancel()
		a.closeDone()
		a.mu.Unlock()
		a.log("info", "worker did not start because it is no longer queued")
		return
	}
	a.mu.Unlock()

	mc := newModelContext(a.rec.ProfilePrompt, a.rec.Brief)
	toolDefs := tools.Definitions()

	for {
		if a.ctx.Err() != nil || a.isStopping() {
			a.finishAborted()
			return
		}
		result, err := a.requestRound(spec, mc, toolDefs)
		if err != nil {
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
				return
			}
			a.finishFailed(err)
			return
		}
		if err := a.recordUsage(result); err != nil {
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
				return
			}
			a.finishFailed(fmt.Errorf("persist usage: %w", err))
			return
		}
		mc.addAssistant(result)
		calls := result.Message.ToolCalls

		if len(calls) == 0 {
			applied, finalized, err := a.finalBoundary(mc, result.Message.Content)
			if err != nil {
				if a.ctx.Err() != nil || a.isStopping() {
					a.finishAborted()
					return
				}
				a.finishFailed(err)
				return
			}
			if finalized {
				return
			}
			if applied {
				if err := a.startNextRound(); err != nil {
					if a.ctx.Err() != nil || a.isStopping() {
						a.finishAborted()
					} else {
						a.finishFailed(err)
					}
					return
				}
				continue
			}
			continue
		}

		if err := validateToolCalls(calls); err != nil {
			a.finishFailed(err)
			return
		}
		for _, call := range calls {
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
				return
			}
			changed, err := a.setActivity("Running " + call.Function.Name)
			if err != nil {
				a.finishFailed(fmt.Errorf("persist tool activity: %w", err))
				return
			}
			_ = changed
			raw, err := normalizeToolArguments(call.Function.Arguments)
			if err != nil {
				a.finishFailed(fmt.Errorf("tool call %q (%s) %w", call.ID, call.Function.Name, err))
				return
			}
			outcome := registry.Run(a.ctx, call.Function.Name, json.RawMessage(raw))
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
				return
			}
			mc.addToolResult(call.ID, call.Function.Name, outcome.Content)
			if err := a.applyToolEffects(outcome); err != nil {
				a.finishFailed(fmt.Errorf("persist tool effects: %w", err))
				return
			}
			if _, err := a.setActivity("Thinking"); err != nil {
				a.finishFailed(fmt.Errorf("persist activity: %w", err))
				return
			}
		}

		if _, err := a.applySteersAtBoundary(mc); err != nil {
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
				return
			}
			a.finishFailed(fmt.Errorf("apply steers: %w", err))
			return
		}
		if err := a.startNextRound(); err != nil {
			if a.ctx.Err() != nil || a.isStopping() {
				a.finishAborted()
			} else {
				a.finishFailed(err)
			}
			return
		}
	}
}

func toolLimitsFromConfig(l config.LimitsConfig) tools.Limits {
	limits := tools.DefaultLimits()
	if l.MaxReadBytes > 0 {
		limits.MaxReadBytes = l.MaxReadBytes
	}
	if l.MaxReadLines > 0 {
		limits.MaxReadLines = l.MaxReadLines
	}
	if l.MaxReadFileBytes > 0 {
		limits.MaxReadFileBytes = l.MaxReadFileBytes
	}
	if l.MaxDirectoryEntries > 0 {
		limits.MaxDirectoryEntries = l.MaxDirectoryEntries
	}
	if l.ToolTimeoutSeconds > 0 {
		limits.CommandTimeout = time.Duration(l.ToolTimeoutSeconds) * time.Second
	}
	if l.AbortGraceSeconds > 0 {
		limits.AbortGrace = time.Duration(l.AbortGraceSeconds) * time.Second
	}
	return limits
}

func (a *workerRuntime) isStopping() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.aborting || a.shuttingDown || a.finalized
}

func (a *workerRuntime) requestRound(spec provider.Spec, mc *modelContext, toolDefs []provider.Tool) (provider.Result, error) {
	mc.Repair()
	mc.MaybeCompact(toolDefs, spec)
	result, err := a.streamOnce(spec, mc, toolDefs)
	if err != nil {
		if a.ctx.Err() != nil {
			return provider.Result{}, err
		}
		if isContextOverflow(err) && mc.Compact(true) {
			retried, retryErr := a.streamOnce(spec, mc, toolDefs)
			if retryErr != nil {
				return provider.Result{}, retryErr
			}
			if retried.FinishReason == "length" {
				return provider.Result{}, errors.New("model response was truncated after context recovery")
			}
			return a.validateFinish(retried)
		}
		return provider.Result{}, err
	}
	if result.FinishReason == "length" {
		if !mc.Compact(true) {
			return provider.Result{}, errors.New("model response was truncated (length) and no earlier context could be compacted")
		}
		retried, err := a.streamOnce(spec, mc, toolDefs)
		if err != nil {
			return provider.Result{}, err
		}
		if retried.FinishReason == "length" {
			return provider.Result{}, errors.New("model response was truncated after context recovery")
		}
		return a.validateFinish(retried)
	}
	return a.validateFinish(result)
}

func (a *workerRuntime) validateFinish(result provider.Result) (provider.Result, error) {
	switch result.FinishReason {
	case "stop", "tool_calls", "function_call":
		return result, nil
	case "":
		return provider.Result{}, errors.New("model response has no finish_reason")
	default:
		return provider.Result{}, fmt.Errorf("model stopped with finish reason %q", result.FinishReason)
	}
}

func (a *workerRuntime) streamOnce(spec provider.Spec, mc *modelContext, toolDefs []provider.Tool) (provider.Result, error) {
	req := provider.Request{
		Provider:  a.rec.Provider,
		ModelID:   a.rec.ModelID,
		Effort:    a.rec.Effort,
		SessionID: a.rec.SessionID,
		Messages:  append([]provider.Message(nil), mc.Messages...),
		Tools:     toolDefs,
	}
	result, err := a.sup.streamer.Stream(a.ctx, req, func() {
		_, _ = a.setActivity("Responding")
	})
	if err != nil {
		if a.ctx.Err() != nil {
			return provider.Result{}, a.ctx.Err()
		}
		return provider.Result{}, err
	}
	return result, nil
}

func validateToolCalls(calls []provider.ToolCall) error {
	if len(calls) > maxToolCallsPerRound {
		return fmt.Errorf("model returned %d tool calls in one round (maximum %d)", len(calls), maxToolCallsPerRound)
	}
	seen := make(map[string]bool, len(calls))
	for _, call := range calls {
		if strings.TrimSpace(call.ID) == "" {
			return errors.New("model returned a tool call without an id")
		}
		if strings.TrimSpace(call.Function.Name) == "" {
			return fmt.Errorf("tool call %q has no function name", call.ID)
		}
		if seen[call.ID] {
			return fmt.Errorf("model returned duplicate tool-call id %q", call.ID)
		}
		seen[call.ID] = true
		if _, err := normalizeToolArguments(call.Function.Arguments); err != nil {
			return fmt.Errorf("tool call %q (%s) %w", call.ID, call.Function.Name, err)
		}
	}
	return nil
}

// normalizeToolArguments accepts empty and JSON null arguments (used by
// providers and zero-argument tools) as an empty object, matching craft's
// `arguments || '{}'` behavior. Any other non-null value must be a valid JSON
// object; truncated objects, arrays, and scalars are rejected.
func normalizeToolArguments(raw string) (string, error) {
	args := strings.TrimSpace(raw)
	if args == "" || args == "null" {
		return "{}", nil
	}
	if !strings.HasPrefix(args, "{") {
		return "", errors.New("arguments must be a JSON object")
	}
	var object map[string]json.RawMessage
	if err := json.Unmarshal([]byte(args), &object); err != nil || object == nil {
		if err == nil {
			err = errors.New("not an object")
		}
		return "", fmt.Errorf("arguments are not valid JSON: %w", err)
	}
	return args, nil
}

// recordUsage accumulates one provider-reported round and persists the public
// usage snapshot. A round without a usage block leaves usage unchanged.
func (a *workerRuntime) recordUsage(result provider.Result) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return nil
	}
	u := result.Usage
	if !a.rec.UsageState.RecordRound(u.PromptTokens, u.CompletionTokens, u.CacheHitTokens, u.Reported, result.GenerationMs) {
		return nil
	}
	a.rec.SyncUsage()
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return err
	}
	return nil
}

func (a *workerRuntime) setActivity(activity string) (bool, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, nil
	}
	if a.rec.CurrentActivity == activity {
		return false, nil
	}
	a.rec.CurrentActivity = activity
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return false, err
	}
	return true, nil
}

func (a *workerRuntime) applyToolEffects(outcome tools.Outcome) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized {
		return nil
	}
	for _, p := range outcome.ChangedPaths {
		duplicate := false
		for _, existing := range a.rec.ChangedPaths {
			if existing == p {
				duplicate = true
				break
			}
		}
		if !duplicate {
			a.rec.ChangedPaths = append(a.rec.ChangedPaths, p)
		}
	}
	for _, ev := range outcome.TestEvidence {
		duplicate := false
		for _, existing := range a.rec.TestEvidence {
			if existing == ev {
				duplicate = true
				break
			}
		}
		if !duplicate && len(a.rec.TestEvidence) < maxEvidence {
			a.rec.TestEvidence = append(a.rec.TestEvidence, ev)
		}
	}
	if a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return nil
	}
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return err
	}
	return nil
}

func (a *workerRuntime) startNextRound() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return context.Canceled
	}
	a.rec.Turn++
	a.rec.CurrentActivity = "Thinking"
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return fmt.Errorf("persist next round: %w", err)
	}
	return nil
}

// applyPendingSteersLocked marks pending rows applied and injects their text.
// The caller holds a.mu, which serializes this with HTTP steer acceptance and
// terminal transitions.
func (a *workerRuntime) applyPendingSteersLocked(mc *modelContext) (bool, error) {
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, nil
	}
	pending, err := a.sup.st.ListPendingSteers(a.id)
	if err != nil {
		return false, err
	}
	if len(pending) == 0 {
		return false, nil
	}
	ids := make([]string, 0, len(pending))
	for _, st := range pending {
		ids = append(ids, st.RequestID)
	}
	applied, err := a.sup.st.ApplyWorkerSteers(a.id, ids)
	if err != nil {
		return false, err
	}
	for _, st := range applied {
		mc.addUser(st.Message)
	}
	return true, nil
}

func (a *workerRuntime) applySteersAtBoundary(mc *modelContext) (bool, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.applyPendingSteersLocked(mc)
}

func truncateResult(content string) string {
	if len(content) <= maxResultBytes {
		return content
	}
	cut := maxResultBytes
	for cut > 0 && !utf8.RuneStart(content[cut]) {
		cut--
	}
	return content[:cut] + "…"
}

// finalBoundary atomically either applies pending steers and starts another
// round, or transitions the Worker to idle. A steer accepted concurrently
// therefore either lands before idle or is rejected by the running check.
func (a *workerRuntime) finalBoundary(mc *modelContext, content string) (applied bool, finalized bool, err error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, false, context.Canceled
	}
	applied, err = a.applyPendingSteersLocked(mc)
	if err != nil {
		return false, false, err
	}
	if applied {
		return true, false, nil
	}
	a.rec.Status = "idle"
	a.rec.CurrentActivity = ""
	a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	a.rec.Result = strings.TrimRight(truncateResult(content), "\n")
	a.rec.Error = ""
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return false, false, err
	}
	a.finalized = true
	a.closeDone()
	a.log("info", "worker idle")
	return false, true, nil
}

func (a *workerRuntime) finishAborted() {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized {
		return
	}
	a.rec.Result = ""
	a.rec.CurrentActivity = ""
	a.rec.Error = ""
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	if a.shuttingDown {
		a.rec.Status = "interrupted"
		a.rec.Error = "node shutting down"
	} else {
		a.rec.Status = "cancelled"
	}
	if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist abort: "+err.Error())
	}
	a.finalized = true
	a.closeDone()
	a.log("info", "worker "+a.rec.Status)
}

func (a *workerRuntime) finishFailed(err error) {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	if a.aborting || a.shuttingDown {
		a.mu.Unlock()
		a.finishAborted()
		return
	}
	message := redact.Bounded(err.Error(), 1000)
	a.rec.Status = "failed"
	a.rec.Result = ""
	a.rec.CurrentActivity = ""
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	a.rec.Error = message
	if _, uerr := a.sup.st.UpdateWorker(&a.rec); uerr != nil {
		a.log("error", "persist failure: "+uerr.Error())
	}
	a.finalized = true
	a.closeDone()
	a.mu.Unlock()
	a.log("error", "worker failed: "+message)
}

// steer atomically records acceptance only while this Worker is running.
func (a *workerRuntime) steer(ctx context.Context, requestID, message string) (model.Worker, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return model.Worker{}, ErrNotRunning
	}
	if ctx != nil && ctx.Err() != nil {
		return model.Worker{}, ctx.Err()
	}
	if _, err := a.sup.st.AcceptWorkerSteer(requestID, a.id, message); err != nil {
		if errors.Is(err, store.ErrNotRunning) || errors.Is(err, store.ErrNotFound) {
			return model.Worker{}, ErrNotRunning
		}
		return model.Worker{}, err
	}
	return a.snapshotLocked(), nil
}

func (a *workerRuntime) steerIdempotent(ctx context.Context, requestID, message string) (model.Worker, []byte, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return model.Worker{}, nil, ErrNotRunning
	}
	if ctx != nil && ctx.Err() != nil {
		return model.Worker{}, nil, ctx.Err()
	}
	worker, response, err := a.sup.st.AcceptWorkerSteerIdempotent(requestID, a.id, message)
	if err != nil {
		if errors.Is(err, store.ErrNotRunning) || errors.Is(err, store.ErrNotFound) {
			return model.Worker{}, nil, ErrNotRunning
		}
		return model.Worker{}, nil, err
	}
	return worker, response, nil
}

func (a *workerRuntime) abort(ctx context.Context) (model.Worker, error) {
	a.mu.Lock()
	if a.finalized {
		snap := a.snapshotLocked()
		a.mu.Unlock()
		return snap, nil
	}
	switch a.rec.Status {
	case "idle", "failed", "interrupted", "cancelled", "dead":
		snap := a.snapshotLocked()
		a.mu.Unlock()
		return snap, nil
	case "queued":
		a.rec.Status = "cancelled"
		a.rec.CurrentActivity = ""
		a.rec.Result = ""
		a.rec.Error = ""
		if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
			a.mu.Unlock()
			return model.Worker{}, err
		}
		a.finalized = true
		a.cancel()
		a.closeDone()
		snap := a.snapshotLocked()
		a.mu.Unlock()
		a.log("info", "worker cancelled")
		return snap, nil
	case "running":
		a.aborting = true
		a.cancel()
		a.mu.Unlock()
	default:
		snap := a.snapshotLocked()
		a.mu.Unlock()
		return snap, nil
	}

	grace := a.sup.settings().Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	wait := grace*2 + 5*time.Second
	if ctx != nil {
		if deadline, ok := ctx.Deadline(); ok {
			if remaining := time.Until(deadline); remaining > 0 && remaining < wait {
				wait = remaining
			}
		}
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-a.done:
	case <-timer.C:
		a.mu.Lock()
		if !a.finalized {
			a.rec.Status = "cancelled"
			a.rec.CurrentActivity = ""
			a.rec.Result = ""
			a.rec.Error = ""
			if a.rec.StartedAt != "" {
				a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
			}
			if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
				a.log("error", "force persist abort: "+err.Error())
			}
			a.finalized = true
			a.closeDone()
		}
		a.mu.Unlock()
	}
	a.mu.Lock()
	snap := a.snapshotLocked()
	a.mu.Unlock()
	return snap, nil
}

func (a *workerRuntime) shutdown() {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	a.shuttingDown = true
	a.aborting = true
	a.cancel()
	if a.rec.Status == "queued" {
		a.rec.Status = "interrupted"
		a.rec.CurrentActivity = ""
		a.rec.Result = ""
		a.rec.Error = "node shutting down"
		if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
			a.log("error", "persist shutdown interrupt: "+err.Error())
		}
		a.finalized = true
		a.closeDone()
		a.mu.Unlock()
		return
	}
	a.mu.Unlock()
	grace := a.sup.settings().Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	timer := time.NewTimer(grace*2 + 5*time.Second)
	defer timer.Stop()
	select {
	case <-a.done:
	case <-timer.C:
		a.mu.Lock()
		if !a.finalized {
			a.rec.Status = "interrupted"
			a.rec.CurrentActivity = ""
			a.rec.Result = ""
			a.rec.Error = "node shutting down"
			if a.rec.StartedAt != "" {
				a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
			}
			if _, err := a.sup.st.UpdateWorker(&a.rec); err != nil {
				a.log("error", "force persist shutdown interrupt: "+err.Error())
			}
			a.finalized = true
			a.closeDone()
		}
		a.mu.Unlock()
	}
}
