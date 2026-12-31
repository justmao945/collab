package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sync"

	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/redact"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

const maxReadToolConcurrency = 4

// runToolBatch executes a model tool batch in call-index order with ordered
// concurrency for maximal consecutive read-only segments. A mutation (or
// unknown tool) is a hard barrier: preceding read results are durably committed
// first, then the single call runs sequentially before any later calls start.
func (a *workerRuntime) runToolBatch(setup *workerSetup, mc *modelContext, wc *model.WorkerContext, latestIdx int, latest provider.Message) error {
	rows, ok := buildToolRows(wc.ToolCalls, latestIdx, latest, mc.Messages)
	if !ok {
		return interrupted(model.WorkerContextInconsistentError)
	}
	for i := 0; i < len(rows); {
		if rows[i].State == model.ToolCallDone {
			i++
			continue
		}
		if model.IsReadOnlyTool(rows[i].ToolName) {
			end := i + 1
			for end < len(rows) && model.IsReadOnlyTool(rows[end].ToolName) {
				end++
			}
			if err := a.runReadToolSegment(setup, mc, latestIdx, latest, rows, i, end); err != nil {
				return err
			}
			i = end
			continue
		}
		if err := a.runSingleTool(setup, mc, rows, latest, i); err != nil {
			return err
		}
		i++
	}
	wc.ToolCalls = rows
	return nil
}

func buildToolRows(ledger []model.WorkerToolCall, latestIdx int, latest provider.Message, messages []provider.Message) ([]model.WorkerToolCall, bool) {
	if len(ledger) != len(latest.ToolCalls) {
		return nil, false
	}
	rows := make([]model.WorkerToolCall, len(latest.ToolCalls))
	seen := make([]bool, len(latest.ToolCalls))
	for _, row := range ledger {
		if row.AssistantOrdinal != latestIdx || row.CallIndex < 0 || row.CallIndex >= len(latest.ToolCalls) {
			return nil, false
		}
		if seen[row.CallIndex] {
			return nil, false
		}
		call := latest.ToolCalls[row.CallIndex]
		if row.CallID != call.ID || row.ToolName != call.Function.Name {
			return nil, false
		}
		if row.State == model.ToolCallDone {
			if row.ResultOrdinal < 0 || row.ResultOrdinal >= len(messages) {
				return nil, false
			}
			result := messages[row.ResultOrdinal]
			if result.Role != "tool" || result.ToolCallID != call.ID {
				return nil, false
			}
		}
		rows[row.CallIndex] = row
		seen[row.CallIndex] = true
	}
	for _, present := range seen {
		if !present {
			return nil, false
		}
	}
	return rows, true
}

func (a *workerRuntime) runReadToolSegment(setup *workerSetup, mc *modelContext, latestIdx int, latest provider.Message, rows []model.WorkerToolCall, start, end int) error {
	active := make([]int, 0, end-start)
	for i := start; i < end; i++ {
		switch rows[i].State {
		case model.ToolCallDone:
			continue
		case model.ToolCallPending, model.ToolCallRunning:
			active = append(active, i)
		case model.ToolCallUnknown:
			return interrupted(model.UnknownToolError(rows[i].ToolName))
		default:
			return interrupted(model.WorkerContextInconsistentError)
		}
	}
	if len(active) == 0 {
		return nil
	}
	if err := a.checkStop(); err != nil {
		return err
	}
	callIndexes := make([]int, len(active))
	rawArgs := make([]string, len(active))
	for k, idx := range active {
		call := latest.ToolCalls[idx]
		raw, err := normalizeToolArguments(call.Function.Arguments)
		if err != nil {
			return fmt.Errorf("tool call %q (%s) %w", call.ID, call.Function.Name, err)
		}
		callIndexes[k] = idx
		rawArgs[k] = raw
	}
	if a.testCrash("before_tool_start") {
		return errSimulatedCrash
	}
	if err := a.markReadToolCallsRunning(latestIdx, callIndexes); err != nil {
		return err
	}
	for _, idx := range active {
		rows[idx].State = model.ToolCallRunning
	}
	if a.testCrash("tool_start_recorded") {
		return errSimulatedCrash
	}

	outcomes := make([]tools.Outcome, len(active))
	workers := min(maxReadToolConcurrency, len(active))
	jobs := make(chan int, len(active))
	for pos := range active {
		jobs <- pos
	}
	close(jobs)
	var wg sync.WaitGroup
	for range workers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for pos := range jobs {
				if a.ctx.Err() != nil {
					return
				}
				idx := active[pos]
				call := latest.ToolCalls[idx]
				outcomes[pos] = a.runTool(a.ctx, setup, call, json.RawMessage(rawArgs[pos]))
			}
		}()
	}
	wg.Wait()
	if err := a.checkStop(); err != nil {
		return err
	}
	if a.testCrash("before_tool_commit") {
		return errSimulatedCrash
	}
	results := make([]store.ReadToolResult, len(active))
	for k, idx := range active {
		call := latest.ToolCalls[idx]
		results[k] = store.ReadToolResult{
			CallIndex: idx,
			Result: model.ContextMessage{
				Role:       "tool",
				ToolCallID: call.ID,
				Content:    outcomes[k].Content,
			},
			ChangedPaths: outcomes[k].ChangedPaths,
			TestEvidence: outcomes[k].TestEvidence,
		}
	}
	ordinals, err := a.commitReadToolResults(latestIdx, results)
	if err != nil {
		if errors.Is(err, errStopped) || errors.Is(err, context.Canceled) ||
			errors.Is(err, context.DeadlineExceeded) || a.ctx.Err() != nil {
			return err
		}
		return err
	}
	for k, idx := range active {
		row := rows[idx]
		row.State = model.ToolCallDone
		row.ResultOrdinal = ordinals[k]
		rows[idx] = row
		call := latest.ToolCalls[idx]
		mc.addToolResult(call.ID, call.Function.Name, outcomes[k].Content)
	}
	if a.testCrash("tool_committed") {
		return errSimulatedCrash
	}
	return nil
}

func (a *workerRuntime) runSingleTool(setup *workerSetup, mc *modelContext, rows []model.WorkerToolCall, latest provider.Message, idx int) error {
	row := rows[idx]
	call := latest.ToolCalls[idx]
	switch row.State {
	case model.ToolCallUnknown:
		return interrupted(model.UnknownToolError(row.ToolName))
	case model.ToolCallRunning:
		// Any running non-read-only call reaching execution has an unknown
		// side-effect outcome and is never replayed, except idempotent
		// barriers whose work only replaces deterministic Worker-owned state.
		if !model.IsIdempotentBarrierTool(row.ToolName) {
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
	rows[idx] = row
	if a.testCrash("tool_start_recorded") {
		return errSimulatedCrash
	}
	outcome := a.runTool(a.ctx, setup, call, json.RawMessage(raw))
	if err := a.checkStop(); err != nil {
		return err
	}
	if a.ctx.Err() != nil {
		return errStopped
	}
	if outcome.UnknownMutation {
		cause := outcome.InternalError
		if cause == nil {
			cause = errors.New("mutation durability outcome is unknown")
		}
		a.log("error", "tool "+call.Function.Name+" mutation outcome unknown: "+redact.Error(cause))
		return interrupted(model.UnknownToolError(call.Function.Name))
	}
	if a.testCrash("before_tool_commit") {
		return errSimulatedCrash
	}
	resultMsg := model.ContextMessage{Role: "tool", ToolCallID: call.ID, Content: outcome.Content}
	resultOrdinal, err := a.commitToolResult(row.AssistantOrdinal, row.CallIndex, resultMsg, outcome.ChangedPaths, outcome.TestEvidence)
	if err != nil {
		if errors.Is(err, errStopped) || errors.Is(err, context.Canceled) ||
			errors.Is(err, context.DeadlineExceeded) || a.ctx.Err() != nil {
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
	rows[idx] = row
	if a.testCrash("tool_committed") {
		return errSimulatedCrash
	}
	return nil
}

func (a *workerRuntime) runTool(ctx context.Context, setup *workerSetup, call provider.ToolCall, raw json.RawMessage) tools.Outcome {
	if hook := a.sup.testToolHook; hook != nil {
		hook(ctx, "start", call.ID, call.Function.Name)
		defer hook(ctx, "done", call.ID, call.Function.Name)
	}
	if _, ok := setup.mcpTools[call.Function.Name]; ok {
		return a.runMCPTool(ctx, setup, call, raw)
	}
	return setup.registry.Run(ctx, call.Function.Name, raw)
}
