package agent

import (
	"errors"

	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

var (
	errStopped        = errors.New("worker stopped")
	errSimulatedCrash = errors.New("simulated worker crash")
)

// interruptedFailure distinguishes recovery/unknown-side-effect interruptions
// from ordinary failures.
type interruptedFailure struct {
	reason string
}

func (e *interruptedFailure) Error() string { return e.reason }

func interrupted(reason string) error {
	return &interruptedFailure{reason: reason}
}

func providerMessagesToContext(messages []provider.Message) []model.ContextMessage {
	out := make([]model.ContextMessage, 0, len(messages))
	for _, m := range messages {
		out = append(out, contextMessageFromProvider(m))
	}
	return out
}

func contextMessageFromProvider(m provider.Message) model.ContextMessage {
	msg := model.ContextMessage{
		Role:             m.Role,
		Content:          m.Content,
		ReasoningContent: m.ReasoningContent,
		ReasoningPresent: m.ReasoningPresent,
		ToolCallID:       m.ToolCallID,
	}
	if len(m.ToolCalls) > 0 {
		msg.ToolCalls = make([]model.ContextToolCall, 0, len(m.ToolCalls))
		for _, call := range m.ToolCalls {
			msg.ToolCalls = append(msg.ToolCalls, model.ContextToolCall{
				ID:   call.ID,
				Type: call.Type,
				Function: model.ContextToolFunction{
					Name:      call.Function.Name,
					Arguments: call.Function.Arguments,
				},
			})
		}
	}
	return msg
}

func contextMessageToProvider(m model.ContextMessage) provider.Message {
	msg := provider.Message{
		Role:             m.Role,
		Content:          m.Content,
		ReasoningContent: m.ReasoningContent,
		ReasoningPresent: m.ReasoningPresent,
		ToolCallID:       m.ToolCallID,
	}
	if len(m.ToolCalls) > 0 {
		msg.ToolCalls = make([]provider.ToolCall, 0, len(m.ToolCalls))
		for _, call := range m.ToolCalls {
			msg.ToolCalls = append(msg.ToolCalls, provider.ToolCall{
				ID:   call.ID,
				Type: call.Type,
				Function: provider.ToolCallFunction{
					Name:      call.Function.Name,
					Arguments: call.Function.Arguments,
				},
			})
		}
	}
	return msg
}

func contextMessagesToProvider(messages []model.ContextMessage) []provider.Message {
	out := make([]provider.Message, 0, len(messages))
	for _, m := range messages {
		out = append(out, contextMessageToProvider(m))
	}
	return out
}

func initialWorkerMessages(profilePrompt, brief, projectInstructions string) []model.ContextMessage {
	return providerMessagesToContext(newModelContext(profilePrompt, brief, projectInstructions).Messages)
}

func modelContextFromWorkerContext(wc model.WorkerContext) *modelContext {
	return &modelContext{
		Messages:         contextMessagesToProvider(wc.Messages),
		LastPromptTokens: wc.LastPromptTokens,
	}
}

func ledgerRowsForAssistant(ordinal int, calls []provider.ToolCall) []model.WorkerToolCall {
	rows := make([]model.WorkerToolCall, 0, len(calls))
	for i, call := range calls {
		rows = append(rows, model.WorkerToolCall{
			AssistantOrdinal: ordinal,
			CallIndex:        i,
			CallID:           call.ID,
			ToolName:         call.Function.Name,
			State:            model.ToolCallPending,
			ResultOrdinal:    -1,
		})
	}
	return rows
}

func mapStoreContextError(err error) error {
	if err == nil {
		return nil
	}
	if errors.Is(err, store.ErrNotRunning) {
		return errStopped
	}
	if errors.Is(err, store.ErrNotFound) || errors.Is(err, store.ErrContextState) {
		return interrupted(model.WorkerContextInconsistentError)
	}
	return err
}

func (a *workerRuntime) commitAssistantResult(result provider.Result) (int, error) {
	msg := contextMessageFromProvider(result.Message)
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return -1, errStopped
	}
	rec, ordinal, err := a.sup.st.CommitAssistantRound(a.id, msg,
		result.Usage.PromptTokens, result.Usage.CompletionTokens, result.Usage.CacheHitTokens,
		result.Usage.Reported, result.GenerationMs)
	if err != nil {
		return -1, mapStoreContextError(err)
	}
	a.rec = rec
	return ordinal, nil
}

func (a *workerRuntime) markReadToolCallsRunning(assistantOrdinal int, callIndexes []int) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return errStopped
	}
	rec, err := a.sup.st.MarkReadToolCallsRunning(a.id, assistantOrdinal, callIndexes)
	if err != nil {
		return mapStoreContextError(err)
	}
	a.rec = rec
	return nil
}

func (a *workerRuntime) commitReadToolResults(assistantOrdinal int, results []store.ReadToolResult) ([]int, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return nil, errStopped
	}
	if a.sup.testCommitResultError != nil {
		if err := a.sup.testCommitResultError(); err != nil {
			return nil, err
		}
	}
	rec, ordinals, err := a.sup.st.CommitReadToolResults(a.id, assistantOrdinal, results)
	if err != nil {
		return nil, mapStoreContextError(err)
	}
	a.rec = rec
	return ordinals, nil
}

func (a *workerRuntime) markToolRunning(assistantOrdinal, callIndex int) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return errStopped
	}
	rec, err := a.sup.st.MarkToolRunning(a.id, assistantOrdinal, callIndex)
	if err != nil {
		return mapStoreContextError(err)
	}
	a.rec = rec
	return nil
}

func (a *workerRuntime) commitToolResult(assistantOrdinal, callIndex int, result model.ContextMessage, outcomePaths, outcomeEvidence []string) (int, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return -1, errStopped
	}
	if a.sup.testCommitResultError != nil {
		if err := a.sup.testCommitResultError(); err != nil {
			return -1, err
		}
	}
	rec, ordinal, err := a.sup.st.CommitToolResult(a.id, assistantOrdinal, callIndex, result, outcomePaths, outcomeEvidence)
	if err != nil {
		return -1, mapStoreContextError(err)
	}
	a.rec = rec
	return ordinal, nil
}

func (a *workerRuntime) persistContext(mc *modelContext) error {
	// Repair must never synthesize missing tool results during recovery; the
	// validated context/ledger is the source of truth. Compaction only rewrites
	// history at a model boundary with an empty ledger.
	if err := a.sup.st.ReplaceWorkerContext(a.id, providerMessagesToContext(mc.Messages), mc.LastPromptTokens); err != nil {
		return mapStoreContextError(err)
	}
	return nil
}
