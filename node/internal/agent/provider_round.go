package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"collab/node/internal/provider"
)

func (a *workerRuntime) requestRound(setup *workerSetup, mc *modelContext) (provider.Result, error) {
	spec := setup.spec
	toolDefs := setup.toolDefs
	retryAllowed := !mc.HasAssistantState()
	skipImages := a.imagesDisabled()
	a.snapshotDigestState(mc)

	// Old oversized tool results are stubbed before insertion (and before
	// compaction), keeping the live context bounded.
	if mc.ShrinkOldToolResults() {
		if err := a.persistContext(mc); err != nil {
			return provider.Result{}, err
		}
		if a.testCrash("context_compacted") {
			return provider.Result{}, errSimulatedCrash
		}
	}
	if mc.MaybeCompact(toolDefs, spec) {
		if err := a.persistContext(mc); err != nil {
			return provider.Result{}, err
		}
		if a.testCrash("context_compacted") {
			return provider.Result{}, errSimulatedCrash
		}
	}

	overflowRetried := false
	imageRetried := false
	workerRetries := 0
	attempt := 0
	started := time.Now()
	for {
		if err := a.checkStop(); err != nil {
			return provider.Result{}, err
		}
		attempt++
		result, hadImages, err := a.streamOnce(setup, mc, retryAllowed, skipImages)
		if err == nil {
			if result.FinishReason == "length" {
				a.recordRoundStats(workerRetries+result.Retries, "", true, false)
				if !mc.Compact(true) {
					return provider.Result{}, errors.New("model response was truncated (length) and no earlier context could be compacted")
				}
				if err := a.persistContext(mc); err != nil {
					return provider.Result{}, err
				}
				if a.testCrash("context_compacted") {
					return provider.Result{}, errSimulatedCrash
				}
				retried, _, rerr := a.streamOnce(setup, mc, retryAllowed, skipImages)
				if rerr != nil {
					return provider.Result{}, rerr
				}
				if retried.FinishReason == "length" {
					return provider.Result{}, errors.New("model response was truncated after context recovery")
				}
				a.recordRoundStats(retried.Retries, "", true, false)
				return a.validateFinish(retried)
			}
			a.recordRoundStats(workerRetries+result.Retries, "", true, false)
			return a.validateFinish(result)
		}
		if a.ctx.Err() != nil {
			return provider.Result{}, err
		}
		totalRetries := workerRetries + provider.RetriesFromError(err)
		if isContextOverflow(err) && !overflowRetried && mc.Compact(true) {
			overflowRetried = true
			if perr := a.persistContext(mc); perr != nil {
				return provider.Result{}, perr
			}
			if a.testCrash("context_compacted") {
				return provider.Result{}, errSimulatedCrash
			}
			continue
		}
		if hadImages && !imageRetried && isImageRejection(err) {
			imageRetried = true
			skipImages = true
			a.recordRoundStats(1, "", false, true)
			continue
		}
		if retryAllowed && provider.IsRetryable(err) && !provider.IsExhausted(err) && attempt < provider.MaxRetryAttempts {
			delay := provider.RetryDelayForError(attempt, err)
			if time.Since(started)+delay <= provider.RetryMaxTotal {
				workerRetries++
				if _, serr := a.setActivity("Waiting"); serr != nil {
					return provider.Result{}, serr
				}
				if !waitRetryDelay(a.ctx, delay) {
					return provider.Result{}, a.ctx.Err()
				}
				if _, serr := a.setActivity("Thinking"); serr != nil {
					return provider.Result{}, serr
				}
				continue
			}
		}
		a.recordRoundStats(totalRetries, provider.FailureClass(err), false, false)
		return provider.Result{}, err
	}
}

func waitRetryDelay(ctx context.Context, delay time.Duration) bool {
	if delay <= 0 {
		return ctx.Err() == nil
	}
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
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

func (a *workerRuntime) streamOnce(setup *workerSetup, mc *modelContext, retryAllowed, skipImages bool) (provider.Result, bool, error) {
	messages, hadImages := a.buildRequestMessages(mc, setup, skipImages)
	mc.lastPromptChars = mc.requestChars(setup.toolDefs)
	req := provider.Request{
		Provider:     a.rec.Provider,
		ModelID:      a.rec.ModelID,
		Effort:       a.rec.Effort,
		SessionID:    a.rec.SessionID,
		Messages:     messages,
		Tools:        setup.toolDefs,
		DisableRetry: !retryAllowed,
	}
	output := make(chan struct{}, 1)
	streamDone := make(chan struct{})
	activityDone := make(chan struct{})
	go func() {
		defer close(activityDone)
		select {
		case <-output:
			_, _ = a.setActivity("Responding")
		case <-streamDone:
			select {
			case <-output:
				_, _ = a.setActivity("Responding")
			default:
			}
		}
	}()
	result, err := a.sup.streamer.Stream(a.ctx, req, func() {
		select {
		case output <- struct{}{}:
		default:
		}
	})
	close(streamDone)
	<-activityDone
	if err != nil {
		if a.ctx.Err() != nil {
			return provider.Result{}, hadImages, a.ctx.Err()
		}
		return provider.Result{}, hadImages, err
	}
	return result, hadImages, nil
}

// normalizeResultToolCalls validates provider tool calls and canonicalizes
// empty/null arguments before any durable assistant commit or execution.
func normalizeResultToolCalls(result *provider.Result) error {
	if len(result.Message.ToolCalls) == 0 {
		result.Message.ToolCalls = nil
		return nil
	}
	calls := make([]provider.ToolCall, len(result.Message.ToolCalls))
	copy(calls, result.Message.ToolCalls)
	for i := range calls {
		args, err := normalizeToolArguments(calls[i].Function.Arguments)
		if err != nil {
			return fmt.Errorf("tool call %q (%s) %w", calls[i].ID, calls[i].Function.Name, err)
		}
		calls[i].Function.Arguments = args
		if calls[i].Type == "" {
			calls[i].Type = "function"
		}
	}
	if err := validateToolCalls(calls); err != nil {
		return err
	}
	result.Message.ToolCalls = calls
	return nil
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
