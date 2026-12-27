package agent

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"collab/node/internal/provider"
)

func (a *workerRuntime) requestRound(spec provider.Spec, mc *modelContext, toolDefs []provider.Tool) (provider.Result, error) {
	if mc.MaybeCompact(toolDefs, spec) {
		if err := a.persistContext(mc); err != nil {
			return provider.Result{}, err
		}
		if a.testCrash("context_compacted") {
			return provider.Result{}, errSimulatedCrash
		}
	}
	result, err := a.streamOnce(spec, mc, toolDefs)
	if err != nil {
		if a.ctx.Err() != nil {
			return provider.Result{}, err
		}
		if isContextOverflow(err) && mc.Compact(true) {
			if perr := a.persistContext(mc); perr != nil {
				return provider.Result{}, perr
			}
			if a.testCrash("context_compacted") {
				return provider.Result{}, errSimulatedCrash
			}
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
		if err := a.persistContext(mc); err != nil {
			return provider.Result{}, err
		}
		if a.testCrash("context_compacted") {
			return provider.Result{}, errSimulatedCrash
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
			return provider.Result{}, a.ctx.Err()
		}
		return provider.Result{}, err
	}
	return result, nil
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
