package store

import (
	"fmt"

	"collab/node/internal/model"
)

func validateInitialWorkerMessages(messages []model.ContextMessage) error {
	if len(messages) != 2 || messages[0].Role != "system" || messages[1].Role != "user" {
		return fmt.Errorf("%w: initial context must be system then user", ErrContextState)
	}
	if messages[0].Content == "" || len(messages[0].ToolCalls) > 0 || len(messages[1].ToolCalls) > 0 {
		return fmt.Errorf("%w: initial context is malformed", ErrContextState)
	}
	return nil
}

func validateCompletedContextHistory(messages []model.ContextMessage) error {
	var open []string
	for i, m := range messages {
		switch m.Role {
		case "system":
			if i != 0 {
				return fmt.Errorf("%w: system message after context start", ErrContextState)
			}
		case "assistant":
			if len(open) > 0 {
				return fmt.Errorf("%w: assistant before tool results", ErrContextState)
			}
			seen := make(map[string]bool, len(m.ToolCalls))
			for _, call := range m.ToolCalls {
				if call.ID == "" || call.Function.Name == "" || seen[call.ID] {
					return fmt.Errorf("%w: malformed historical tool call", ErrContextState)
				}
				seen[call.ID] = true
				open = append(open, call.ID)
			}
		case "tool":
			if m.ToolCallID == "" || len(open) == 0 || m.ToolCallID != open[0] {
				return fmt.Errorf("%w: tool result without matching call in call order", ErrContextState)
			}
			open = open[1:]
		case "user":
			if len(open) > 0 {
				return fmt.Errorf("%w: user before tool results", ErrContextState)
			}
		default:
			return fmt.Errorf("%w: invalid context role %q", ErrContextState, m.Role)
		}
	}
	if len(open) > 0 {
		return fmt.Errorf("%w: missing historical tool results", ErrContextState)
	}
	return nil
}

// ValidateWorkerContext verifies the persisted initial messages, completed
// historical tool batches, active assistant tool-call ledger, and awaiting
// invariant. It never synthesizes missing context or results.
func ValidateWorkerContext(rec model.WorkerRecord, wc model.WorkerContext) error {
	if len(wc.Messages) < 2 || wc.Messages[0].Role != "system" || wc.Messages[1].Role != "user" || wc.Messages[0].Content == "" {
		return fmt.Errorf("%w: initial context is missing", ErrContextState)
	}
	if wc.LastPromptTokens < 0 {
		return fmt.Errorf("%w: negative prompt token count", ErrContextState)
	}
	if wc.AwaitingModel {
		if len(wc.ToolCalls) != 0 {
			return fmt.Errorf("%w: ledger exists while awaiting model", ErrContextState)
		}
		if err := validateCompletedContextHistory(wc.Messages); err != nil {
			return err
		}
		last := wc.Messages[len(wc.Messages)-1].Role
		if last != "user" && last != "tool" {
			return fmt.Errorf("%w: awaiting model with trailing %s message", ErrContextState, last)
		}
		return nil
	}
	latest := -1
	for i := len(wc.Messages) - 1; i >= 0; i-- {
		if wc.Messages[i].Role == "assistant" {
			latest = i
			break
		}
	}
	if latest < 0 {
		return fmt.Errorf("%w: no assistant message", ErrContextState)
	}
	if err := validateCompletedContextHistory(wc.Messages[:latest]); err != nil {
		return err
	}
	msg := wc.Messages[latest]
	seenIDs := make(map[string]bool, len(msg.ToolCalls))
	for ci, call := range msg.ToolCalls {
		if call.ID == "" || call.Function.Name == "" || call.Function.Arguments == "" {
			return fmt.Errorf("%w: malformed tool call %d", ErrContextState, ci)
		}
		if seenIDs[call.ID] {
			return fmt.Errorf("%w: duplicate tool call id", ErrContextState)
		}
		seenIDs[call.ID] = true
	}
	if len(msg.ToolCalls) == 0 {
		if len(wc.ToolCalls) != 0 {
			return fmt.Errorf("%w: ledger exists without active tool calls", ErrContextState)
		}
		for i := latest + 1; i < len(wc.Messages); i++ {
			if wc.Messages[i].Role != "user" {
				return fmt.Errorf("%w: final assistant with trailing %s message", ErrContextState, wc.Messages[i].Role)
			}
		}
		last := wc.Messages[len(wc.Messages)-1].Role
		if last != "assistant" && last != "user" {
			return fmt.Errorf("%w: final assistant with trailing %s message", ErrContextState, last)
		}
		return nil
	}
	byIndex := make(map[int]model.WorkerToolCall, len(msg.ToolCalls))
	resultOrdinals := make(map[int]bool, len(msg.ToolCalls))
	resultRows := make(map[int]int, len(msg.ToolCalls))
	for _, row := range wc.ToolCalls {
		if row.AssistantOrdinal != latest {
			return fmt.Errorf("%w: ledger for non-latest assistant", ErrContextState)
		}
		if row.CallIndex < 0 || row.CallIndex >= len(msg.ToolCalls) {
			return fmt.Errorf("%w: ledger call index out of range", ErrContextState)
		}
		if _, dup := byIndex[row.CallIndex]; dup {
			return fmt.Errorf("%w: duplicate ledger row", ErrContextState)
		}
		call := msg.ToolCalls[row.CallIndex]
		if row.CallID != call.ID || row.ToolName != call.Function.Name {
			return fmt.Errorf("%w: ledger call mismatch", ErrContextState)
		}
		switch row.State {
		case model.ToolCallPending, model.ToolCallRunning, model.ToolCallUnknown:
			if row.ResultOrdinal != -1 {
				return fmt.Errorf("%w: unfinished tool has result ordinal", ErrContextState)
			}
		case model.ToolCallDone:
			if row.ResultOrdinal <= latest || row.ResultOrdinal >= len(wc.Messages) {
				return fmt.Errorf("%w: tool result ordinal out of range", ErrContextState)
			}
			result := wc.Messages[row.ResultOrdinal]
			if result.Role != "tool" || result.ToolCallID != row.CallID {
				return fmt.Errorf("%w: tool result message mismatch", ErrContextState)
			}
			if resultOrdinals[row.ResultOrdinal] {
				return fmt.Errorf("%w: duplicate tool result ordinal", ErrContextState)
			}
			resultOrdinals[row.ResultOrdinal] = true
			resultRows[row.ResultOrdinal] = row.CallIndex
		default:
			return fmt.Errorf("%w: invalid ledger state", ErrContextState)
		}
		byIndex[row.CallIndex] = row
	}
	if len(byIndex) != len(msg.ToolCalls) {
		return fmt.Errorf("%w: active tool ledger is incomplete", ErrContextState)
	}
	expectedCall := 0
	for i := latest + 1; i < len(wc.Messages); i++ {
		message := wc.Messages[i]
		switch message.Role {
		case "tool":
			if !resultOrdinals[i] {
				return fmt.Errorf("%w: tool result without done ledger row", ErrContextState)
			}
			if callIndex, ok := resultRows[i]; !ok || callIndex != expectedCall {
				return fmt.Errorf("%w: tool results are not in call order", ErrContextState)
			}
			expectedCall++
		case "user":
			if len(resultOrdinals) != len(msg.ToolCalls) {
				return fmt.Errorf("%w: steer applied before all tool results", ErrContextState)
			}
			for j := i + 1; j < len(wc.Messages); j++ {
				if wc.Messages[j].Role != "user" {
					return fmt.Errorf("%w: tool batch interrupted by non-user message", ErrContextState)
				}
			}
		default:
			return fmt.Errorf("%w: unexpected %s message after active assistant", ErrContextState, message.Role)
		}
	}
	return nil
}

func validatePersistedAssistantMessage(msg model.ContextMessage) error {
	if msg.Role != "assistant" {
		return fmt.Errorf("%w: provider message is not assistant", ErrContextState)
	}
	seen := make(map[string]bool, len(msg.ToolCalls))
	for _, call := range msg.ToolCalls {
		if call.ID == "" || call.Function.Name == "" || call.Function.Arguments == "" {
			return fmt.Errorf("%w: assistant tool call is malformed", ErrContextState)
		}
		if seen[call.ID] {
			return fmt.Errorf("%w: duplicate assistant tool call id", ErrContextState)
		}
		seen[call.ID] = true
	}
	return nil
}
