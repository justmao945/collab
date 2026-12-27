package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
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
	maxResultBytes       = 512 << 10
)

type workerSetup struct {
	root     string
	spec     provider.Spec
	registry *tools.Registry
	toolDefs []provider.Tool
}

func (s *workerSetup) Close() {
	if s != nil && s.registry != nil {
		s.registry.Close()
	}
}

func (a *workerRuntime) run() {
	defer a.closeDone()
	if a.sup.beforeStartHook != nil {
		a.sup.beforeStartHook()
	}
	a.mu.Lock()
	status := a.rec.Status
	a.mu.Unlock()
	var err error
	switch status {
	case "queued":
		err = a.runFresh()
	case "running":
		err = a.runResume()
	default:
		return
	}
	if err == nil {
		return
	}
	if errors.Is(err, errSimulatedCrash) {
		a.mu.Lock()
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
		return
	}
	if errors.Is(err, errStopped) || a.isStopping() || a.ctx.Err() != nil {
		a.handleStopped()
		return
	}
	var intr *interruptedFailure
	if errors.As(err, &intr) {
		a.finishInterrupted(intr.reason)
		return
	}
	a.finishFailed(err)
}

func (a *workerRuntime) runFresh() error {
	if err := a.checkStop(); err != nil {
		return err
	}
	setup, err := a.setupRuntime()
	if err != nil {
		return err
	}
	defer setup.Close()
	instructionFiles, err := loadProjectInstructions(setup.root)
	if err != nil {
		return err
	}
	projectInstructions, err := formatProjectInstructions(instructionFiles)
	if err != nil {
		return err
	}
	a.mu.Lock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "queued" {
		a.mu.Unlock()
		return errStopped
	}
	initial := initialWorkerMessages(a.rec.ProfilePrompt, a.rec.Brief, projectInstructions)
	a.rec.CurrentActivity = "Thinking"
	a.rec.Turn = 1
	a.rec.Error = ""
	started, err := a.sup.st.StartWorker(&a.rec, initial)
	if err != nil {
		a.mu.Unlock()
		return fmt.Errorf("persist Worker start: %w", err)
	}
	if !started {
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
		a.log("info", "worker did not start because it is no longer queued")
		return nil
	}
	rec := a.rec
	a.mu.Unlock()
	if a.testCrash("start_committed") {
		return errSimulatedCrash
	}
	wc, err := a.sup.st.GetWorkerContext(a.id)
	if err != nil {
		return interrupted(model.WorkerContextInconsistentError)
	}
	if err := store.ValidateWorkerContext(rec, wc); err != nil {
		return interrupted(model.WorkerContextInconsistentError)
	}
	mc := modelContextFromWorkerContext(wc)
	return a.drive(setup, mc, wc)
}

func (a *workerRuntime) runResume() error {
	if err := a.checkStop(); err != nil {
		return err
	}
	setup, err := a.setupRuntime()
	if err != nil {
		return err
	}
	defer setup.Close()
	wc, err := a.sup.st.GetWorkerContext(a.id)
	if err != nil {
		return interrupted(model.WorkerContextInconsistentError)
	}
	a.mu.Lock()
	rec := a.rec
	a.mu.Unlock()
	if err := store.ValidateWorkerContext(rec, wc); err != nil {
		return interrupted(model.WorkerContextInconsistentError)
	}
	if _, err := a.setActivity("Resuming"); err != nil {
		return err
	}
	mc := modelContextFromWorkerContext(wc)
	return a.drive(setup, mc, wc)
}

func (a *workerRuntime) setupRuntime() (*workerSetup, error) {
	root := a.rec.ProjectRoot
	if root == "" {
		return nil, errors.New("worker has no frozen project root")
	}
	info, err := os.Stat(root)
	if err != nil || !info.IsDir() {
		if err == nil {
			err = errors.New("not a directory")
		}
		return nil, fmt.Errorf("project root: %w", err)
	}
	spec, ok := provider.Lookup(a.rec.Provider, a.rec.ModelID)
	if !ok {
		return nil, fmt.Errorf("provider/model %s/%s is not supported by the native Worker runtime", a.rec.Provider, a.rec.ModelID)
	}
	if _, err := provider.ResolveEffort(spec, a.rec.Effort); err != nil {
		return nil, err
	}
	a.mu.Lock()
	if a.rec.ContextWindow <= 0 {
		a.rec.ContextWindow = spec.ContextWindow
	}
	a.mu.Unlock()
	settings := a.sup.settings()
	registry, err := tools.New(root, toolLimitsFromConfig(settings.Limits))
	if err != nil {
		return nil, err
	}
	return &workerSetup{
		root:     root,
		spec:     spec,
		registry: registry,
		toolDefs: tools.Definitions(),
	}, nil
}

func (a *workerRuntime) drive(setup *workerSetup, mc *modelContext, wc model.WorkerContext) error {
	for {
		if err := a.checkStop(); err != nil {
			return err
		}
		if wc.AwaitingModel {
			if a.testCrash("before_provider_request") {
				return errSimulatedCrash
			}
			result, err := a.requestRound(setup.spec, mc, setup.toolDefs)
			if err != nil {
				return err
			}
			if err := normalizeResultToolCalls(&result); err != nil {
				return err
			}
			result.Message.Role = "assistant"
			if a.testCrash("before_assistant_commit") {
				return errSimulatedCrash
			}
			ordinal, err := a.commitAssistantResult(result)
			if err != nil {
				return err
			}
			if err := a.checkStop(); err != nil {
				return err
			}
			mc.addAssistant(result)
			wc.AwaitingModel = false
			wc.ToolCalls = ledgerRowsForAssistant(ordinal, result.Message.ToolCalls)
			if a.testCrash("assistant_committed") {
				return errSimulatedCrash
			}
			continue
		}
		latestIdx := latestAssistantIndex(mc.Messages)
		if latestIdx < 0 {
			return interrupted(model.WorkerContextInconsistentError)
		}
		latest := mc.Messages[latestIdx]
		if len(latest.ToolCalls) > 0 {
			if err := a.runToolBatch(setup, mc, &wc, latestIdx, latest); err != nil {
				return err
			}
			if a.testCrash("before_boundary") {
				return errSimulatedCrash
			}
			if _, err := a.boundary(mc, &wc, false, ""); err != nil {
				return err
			}
			continue
		}
		if len(wc.ToolCalls) != 0 {
			return interrupted(model.WorkerContextInconsistentError)
		}
		switch mc.Messages[len(mc.Messages)-1].Role {
		case "assistant":
			finalized, err := a.boundary(mc, &wc, true, latest.Content)
			if err != nil {
				return err
			}
			if finalized {
				return nil
			}
		case "user":
			if _, err := a.boundary(mc, &wc, false, ""); err != nil {
				return err
			}
		default:
			return interrupted(model.WorkerContextInconsistentError)
		}
	}
}

func latestAssistantIndex(messages []provider.Message) int {
	for i := len(messages) - 1; i >= 0; i-- {
		if messages[i].Role == "assistant" {
			return i
		}
	}
	return -1
}

func (a *workerRuntime) runToolBatch(setup *workerSetup, mc *modelContext, wc *model.WorkerContext, latestIdx int, latest provider.Message) error {
	rowsByIndex := make(map[int]model.WorkerToolCall, len(wc.ToolCalls))
	for _, row := range wc.ToolCalls {
		if row.AssistantOrdinal != latestIdx || row.CallIndex < 0 || row.CallIndex >= len(latest.ToolCalls) {
			return interrupted(model.WorkerContextInconsistentError)
		}
		if _, dup := rowsByIndex[row.CallIndex]; dup {
			return interrupted(model.WorkerContextInconsistentError)
		}
		call := latest.ToolCalls[row.CallIndex]
		if row.CallID != call.ID || row.ToolName != call.Function.Name {
			return interrupted(model.WorkerContextInconsistentError)
		}
		rowsByIndex[row.CallIndex] = row
	}
	if len(rowsByIndex) != len(latest.ToolCalls) {
		return interrupted(model.WorkerContextInconsistentError)
	}
	rows := make([]model.WorkerToolCall, len(latest.ToolCalls))
	for i, call := range latest.ToolCalls {
		row, ok := rowsByIndex[i]
		if !ok {
			return interrupted(model.WorkerContextInconsistentError)
		}
		rows[i] = row
		if row.State == model.ToolCallDone {
			if row.ResultOrdinal < 0 || row.ResultOrdinal >= len(mc.Messages) {
				return interrupted(model.WorkerContextInconsistentError)
			}
			result := mc.Messages[row.ResultOrdinal]
			if result.Role != "tool" || result.ToolCallID != call.ID {
				return interrupted(model.WorkerContextInconsistentError)
			}
			continue
		}
		switch row.State {
		case model.ToolCallUnknown:
			return interrupted(model.UnknownToolError(row.ToolName))
		case model.ToolCallRunning:
			if !model.IsReadOnlyTool(row.ToolName) {
				return interrupted(model.UnknownToolError(row.ToolName))
			}
		case model.ToolCallPending:
		default:
			return interrupted(model.WorkerContextInconsistentError)
		}
		if err := a.checkStop(); err != nil {
			return err
		}
		raw, err := normalizeToolArguments(call.Function.Arguments)
		if err != nil {
			return fmt.Errorf("tool call %q (%s) %w", call.ID, call.Function.Name, err)
		}
		if a.testCrash("before_tool_start") {
			return errSimulatedCrash
		}
		if err := a.markToolRunning(row.AssistantOrdinal, row.CallIndex); err != nil {
			return err
		}
		row.State = model.ToolCallRunning
		rows[i] = row
		if a.testCrash("tool_start_recorded") {
			return errSimulatedCrash
		}
		outcome := setup.registry.Run(a.ctx, call.Function.Name, json.RawMessage(raw))
		if err := a.checkStop(); err != nil {
			return err
		}
		if a.ctx.Err() != nil {
			return errStopped
		}
		if a.testCrash("before_tool_commit") {
			return errSimulatedCrash
		}
		resultMsg := model.ContextMessage{Role: "tool", ToolCallID: call.ID, Content: outcome.Content}
		resultOrdinal, err := a.commitToolResult(row.AssistantOrdinal, row.CallIndex, resultMsg, outcome.ChangedPaths, outcome.TestEvidence)
		if err != nil {
			if errors.Is(err, errStopped) || errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) || a.ctx.Err() != nil {
				return err
			}
			if !model.IsReadOnlyTool(call.Function.Name) {
				a.log("error", "persist "+call.Function.Name+" tool result: "+redact.Error(err))
				return interrupted(model.UnknownToolError(call.Function.Name))
			}
			return err
		}
		mc.addToolResult(call.ID, call.Function.Name, outcome.Content)
		row.State = model.ToolCallDone
		row.ResultOrdinal = resultOrdinal
		rows[i] = row
		if a.testCrash("tool_committed") {
			return errSimulatedCrash
		}
	}
	wc.ToolCalls = rows
	return nil
}

// boundary applies pending steers atomically before either starting the next
// model round (turn increment once) or finalizing idle from the persisted final
// assistant message without another provider request.
func (a *workerRuntime) boundary(mc *modelContext, wc *model.WorkerContext, final bool, content string) (bool, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, errStopped
	}
	applied, err := a.applyPendingSteersLocked(mc)
	if err != nil {
		return false, err
	}
	if applied && a.testCrash("steer_applied") {
		return false, errSimulatedCrash
	}
	if final && !applied {
		if a.testCrash("before_finalize") {
			return false, errSimulatedCrash
		}
		a.rec.Status = "idle"
		a.rec.CurrentActivity = ""
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
		a.rec.Result = strings.TrimRight(truncateResult(content), "\n")
		a.rec.Error = ""
		if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
			return false, err
		}
		a.finalized = true
		a.closeDone()
		a.log("info", "worker idle")
		return true, nil
	}
	rec, err := a.sup.st.BeginNextRound(a.id)
	if err != nil {
		return false, mapStoreContextError(err)
	}
	a.rec = rec
	wc.AwaitingModel = true
	wc.ToolCalls = nil
	if a.testCrash("round_started") {
		return false, errSimulatedCrash
	}
	return false, nil
}

func (a *workerRuntime) applyPendingSteersLocked(mc *modelContext) (bool, error) {
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, errStopped
	}
	_, messages, err := a.sup.st.ApplyWorkerSteersWithContext(a.id)
	if err != nil {
		return false, mapStoreContextError(err)
	}
	for _, msg := range messages {
		mc.addUser(msg.Content)
	}
	return len(messages) > 0, nil
}

func (a *workerRuntime) checkStop() error {
	if a.ctx.Err() != nil {
		return errStopped
	}
	if a.isStopping() {
		return errStopped
	}
	return nil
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
