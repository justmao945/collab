package agent

import (
	"errors"
	"fmt"
	"os"
	"strings"
	"time"
	"unicode/utf8"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

const (
	maxToolCallsPerRound = 32
	maxResultBytes       = 512 << 10
)

type workerSetup struct {
	root                    string
	spec                    provider.Spec
	registry                *tools.Registry
	toolDefs                []provider.Tool
	mcpTools                map[string]mcpBinding
	contextThresholdPercent int
	summarizer              SummarizeFunc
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
	executor := a.rec.Executor
	a.mu.Unlock()
	if executor == "omp" {
		if status != "queued" {
			a.mu.Lock()
			a.finalized = true
			a.cancel()
			a.mu.Unlock()
			a.log("warning", "omp worker is not queued; not resuming")
			return
		}
		if err := a.runOmp(); err != nil {
			if a.isStopping() || a.ctx.Err() != nil {
				a.handleOmpStopped()
			} else {
				a.finishFailed(err)
			}
		}
		return
	}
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
	skillSnaps, skillCatalog, err := discoverWorkerSkills(setup.root, a.sup.st.CanonicalDataDir())
	if err != nil {
		return err
	}
	systemContext := projectInstructions
	if skillCatalog != "" {
		if systemContext != "" {
			systemContext += "\n\n"
		}
		systemContext += skillCatalog
	}
	mcpSnapshot, err := a.prepareWorkerMCP(a.ctx, setup, false, nil)
	if err != nil {
		return err
	}
	applyWorkerSkills(setup, skillSnaps)
	a.mu.Lock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "queued" {
		a.mu.Unlock()
		return errStopped
	}
	a.rec.Skills = skillSnaps
	a.rec.MCP = mcpSnapshot
	initial := initialWorkerMessages(a.rec.ProfilePrompt, a.rec.Brief, systemContext)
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
	setup.configureContext(mc)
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
	if _, err := a.prepareWorkerMCP(a.ctx, setup, true, rec.MCP); err != nil {
		if errors.Is(err, errMCPChanged) {
			return interrupted(err.Error())
		}
		return err
	}
	applyWorkerSkills(setup, rec.Skills)
	if _, err := a.setActivity("Resuming"); err != nil {
		return err
	}
	mc := modelContextFromWorkerContext(wc)
	setup.configureContext(mc)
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
	agentsCfg := settings.Agents
	if agentsCfg == nil {
		agentsCfg = a.sup.st.Config().Agents
	}
	threshold := a.rec.ContextThresholdPercent
	if threshold <= 0 {
		tier := strings.TrimSpace(a.rec.Tier)
		if tier == "" {
			tier = strings.TrimPrefix(strings.TrimSpace(a.rec.ProfileID), "omp-")
		}
		threshold = config.ContextThresholdPercentFor(agentsCfg, tier)
	}
	if threshold <= 0 {
		threshold = config.DefaultContextCompactionPercent
	}
	sessionID := strings.TrimSpace(a.rec.SessionID)
	if sessionID == "" {
		sessionID = a.rec.ID
	}
	webCfg := settings.Web
	if webCfg == nil {
		webCfg = a.sup.st.Config().Web
	}
	var webOpts *tools.WebOptions
	if webCfg != nil {
		webOpts = &tools.WebOptions{FetchEnabled: webCfg.FetchEnabled()}
		if webCfg.Search != nil {
			webOpts.SearchProvider = webCfg.Search.Provider
			webOpts.SearchAPIKey = webCfg.Search.ResolveAPIKey()
			webOpts.SearchEndpoint = webCfg.Search.Endpoint
		}
	}
	registry, err := tools.NewWithOptions(root, toolLimitsFromConfig(settings.Limits), tools.Options{
		Vision: spec.Vision,
		Web:    webOpts,
	})
	if err != nil {
		return nil, err
	}
	a.mu.Lock()
	todos := append([]model.WorkerTodo(nil), a.rec.Todos...)
	a.mu.Unlock()
	registry.SetTodos(todos)
	registry.SetObserver(a.handleToolEvent)
	if a.sup.testRegistryHook != nil {
		a.sup.testRegistryHook(registry)
	}
	return &workerSetup{
		root:                    root,
		spec:                    spec,
		registry:                registry,
		toolDefs:                registry.Definitions(),
		contextThresholdPercent: threshold,
		summarizer:              newProviderSummarizer(a.sup.streamer, spec, sessionID+"-summarize"),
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
			result, err := a.requestRound(setup, mc)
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
		forced := hasFinalReportRequest(mc)
		if len(latest.ToolCalls) > 0 {
			if forced {
				// The forced final-report round returned tool calls: never
				// execute them; synthesize the bounded fallback report.
				return a.finalizeFallback()
			}
			if err := a.runToolBatch(setup, mc, &wc, latestIdx, latest); err != nil {
				return err
			}
			if a.testCrash("before_boundary") {
				return errSimulatedCrash
			}
			if a.atRoundLimit() {
				if err := a.forceFinalReport(mc, &wc); err != nil {
					return err
				}
				continue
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
			if emptyAssistantFinal(latest) {
				if forced {
					return a.finalizeFallback()
				}
				if err := a.forceFinalReport(mc, &wc); err != nil {
					return err
				}
				continue
			}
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
