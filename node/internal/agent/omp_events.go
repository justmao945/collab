package agent

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/omprpc"
	"collab/node/internal/redact"
	"collab/node/internal/tools"
)

type ompPromptResult struct {
	ID             string          `json:"id"`
	AgentInvoked   bool            `json:"agentInvoked"`
	Status         string          `json:"status"`
	Error          json.RawMessage `json:"error"`
	SessionSettled bool            `json:"sessionSettled"`
}

func parsePromptResult(raw json.RawMessage) (ompPromptResult, error) {
	var pr ompPromptResult
	if err := json.Unmarshal(raw, &pr); err != nil {
		return pr, err
	}
	return pr, nil
}

func (p ompPromptResult) errorMessage() string {
	if len(p.Error) == 0 {
		return ""
	}
	var obj struct {
		Message string `json:"message"`
		Code    string `json:"code"`
	}
	if err := json.Unmarshal(p.Error, &obj); err == nil && obj.Message != "" {
		return obj.Message
	}
	var text string
	if err := json.Unmarshal(p.Error, &text); err == nil {
		return text
	}
	return string(p.Error)
}

func (s *ompSession) handleFrame(frame omprpc.Frame) error {
	switch frame.Type {
	case "agent_start":
		return s.a.updateOmpRunning(func(rec *model.WorkerRecord) { rec.Turn++ })
	case "message_update":
		return s.handleMessageUpdate(frame.Raw)
	case "message_end":
		return s.handleMessageEnd(frame.Raw)
	case "tool_execution_start":
		return s.handleToolStart(frame.Raw)
	case "tool_execution_end":
		return s.handleToolEnd(frame.Raw)
	case "auto_compaction_start":
		return s.a.ompSetActivity("Compacting")
	case "auto_compaction_end":
		return s.a.ompSetActivity("Thinking")
	case "extension_ui_request":
		return s.handleExtensionUI(frame.Raw)
	case "notice":
		s.logNotice(frame.Raw)
		return nil
	case "agent_end":
		return s.handleAgentEnd()
	case "prompt_result":
		return s.handlePromptResult(frame.Raw)
	case "session_settled":
		return nil
	default:
		return nil
	}
}

func (s *ompSession) handleMessageUpdate(raw json.RawMessage) error {
	var ev struct {
		AssistantMessageEvent struct {
			Type string `json:"type"`
		} `json:"assistantMessageEvent"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return nil
	}
	if ev.AssistantMessageEvent.Type == "text_delta" {
		return s.a.ompSetActivity("Responding")
	}
	return nil
}

func (s *ompSession) handleMessageEnd(raw json.RawMessage) error {
	var ev struct {
		Message struct {
			Role      string `json:"role"`
			Timestamp int64  `json:"timestamp"`
			Usage     *struct {
				Input     int `json:"input"`
				Output    int `json:"output"`
				CacheRead int `json:"cacheRead"`
			} `json:"usage"`
		} `json:"message"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return fmt.Errorf("omp message_end: %w", err)
	}
	if ev.Message.Role != "assistant" {
		return nil
	}
	reported := ev.Message.Usage != nil
	input, output, cacheRead := 0, 0, 0
	if ev.Message.Usage != nil {
		input = ev.Message.Usage.Input
		output = ev.Message.Usage.Output
		cacheRead = ev.Message.Usage.CacheRead
	}
	var generationMs int64
	if ev.Message.Timestamp > 0 {
		if now := time.Now().UnixMilli(); now > ev.Message.Timestamp {
			generationMs = now - ev.Message.Timestamp
		}
	}
	return s.a.updateOmpRunning(func(rec *model.WorkerRecord) {
		rec.UsageState.RecordRound(input, output, cacheRead, reported, generationMs)
	})
}

func (s *ompSession) handleToolStart(raw json.RawMessage) error {
	var ev struct {
		ToolCallID string          `json:"toolCallId"`
		ToolName   string          `json:"toolName"`
		Args       json.RawMessage `json:"args"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return fmt.Errorf("omp tool_execution_start: %w", err)
	}
	var args map[string]any
	if len(ev.Args) > 0 {
		_ = json.Unmarshal(ev.Args, &args)
	}
	var path string
	if ev.ToolName == "edit" || ev.ToolName == "write" {
		if p, ok := args["path"].(string); ok {
			path = strings.TrimSpace(p)
		}
	}
	var bashCommand, startedEntry string
	var isBashCheck bool
	if ev.ToolName == "bash" {
		if cmd, ok := args["command"].(string); ok {
			bashCommand = strings.TrimSpace(cmd)
			if bashCommand != "" {
				startedEntry, isBashCheck = tools.CheckCommandEvidence(bashCommand, "started")
			}
		}
	}
	err := s.a.updateOmpRunning(func(rec *model.WorkerRecord) {
		rec.CurrentActivity = "Running " + ev.ToolName
		if path != "" {
			rec.ChangedPaths = appendUniqueString(rec.ChangedPaths, path)
		}
		if isBashCheck {
			rec.TestEvidence = appendUniqueEvidence(rec.TestEvidence, startedEntry)
		}
	})
	if err != nil {
		return err
	}
	if isBashCheck {
		s.pendingBash[ev.ToolCallID] = ompPendingBash{command: bashCommand, entry: startedEntry}
	}
	return nil
}

func (s *ompSession) handleToolEnd(raw json.RawMessage) error {
	var ev struct {
		ToolCallID string          `json:"toolCallId"`
		ToolName   string          `json:"toolName"`
		Result     json.RawMessage `json:"result"`
		IsError    bool            `json:"isError"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return fmt.Errorf("omp tool_execution_end: %w", err)
	}
	pending, hasPending := s.pendingBash[ev.ToolCallID]
	finalEntry := ""
	if hasPending {
		delete(s.pendingBash, ev.ToolCallID)
		status := ompBashStatus(ev.Result, ev.IsError)
		finalEntry, _ = tools.CheckCommandEvidence(pending.command, status)
	}
	return s.a.updateOmpRunning(func(rec *model.WorkerRecord) {
		rec.CurrentActivity = "Thinking"
		if hasPending && finalEntry != "" {
			rec.TestEvidence = replaceEvidence(rec.TestEvidence, pending.entry, finalEntry)
		}
	})
}

func appendUniqueString(list []string, value string) []string {
	for _, existing := range list {
		if existing == value {
			return list
		}
	}
	return append(list, value)
}

func appendUniqueEvidence(list []string, value string) []string {
	for _, existing := range list {
		if existing == value {
			return list
		}
	}
	if len(list) >= model.MaxWorkerTestEvidence {
		return list
	}
	return append(list, value)
}

func replaceEvidence(list []string, oldEntry, finalEntry string) []string {
	out := make([]string, 0, len(list)+1)
	replaced := false
	for _, entry := range list {
		if oldEntry != "" && entry == oldEntry && !replaced {
			replaced = true
			if !containsString(out, finalEntry) {
				out = append(out, finalEntry)
			}
			continue
		}
		if entry == finalEntry || containsString(out, entry) {
			continue
		}
		out = append(out, entry)
	}
	if !replaced && finalEntry != "" && !containsString(out, finalEntry) && len(out) < model.MaxWorkerTestEvidence {
		out = append(out, finalEntry)
	}
	if len(out) > model.MaxWorkerTestEvidence {
		out = out[:model.MaxWorkerTestEvidence]
	}
	return out
}

func containsString(list []string, value string) bool {
	for _, item := range list {
		if item == value {
			return true
		}
	}
	return false
}

var ompBashExitPattern = regexp.MustCompile(`(?m)^Command exited with code (-?\d+)\.`)

func ompBashStatus(raw json.RawMessage, isError bool) string {
	var result struct {
		Content []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		} `json:"content"`
		Details map[string]any `json:"details"`
	}
	_ = json.Unmarshal(raw, &result)
	for _, key := range []string{"exitCode", "exit_code", "status"} {
		if value, ok := result.Details[key]; ok {
			if number, ok := value.(float64); ok && number == float64(int64(number)) {
				return fmt.Sprintf("exit %d", int64(number))
			}
		}
	}
	if timedOut, ok := result.Details["timedOut"].(bool); ok && timedOut {
		return "timed out"
	}
	var text strings.Builder
	for _, block := range result.Content {
		if block.Type == "text" || block.Type == "" {
			text.WriteString(block.Text)
			text.WriteByte('\n')
		}
	}
	body := text.String()
	if strings.Contains(body, "Command timed out.") || strings.Contains(body, "timed out after") {
		return "timed out"
	}
	if match := ompBashExitPattern.FindStringSubmatch(body); len(match) == 2 {
		return "exit " + match[1]
	}
	if isError {
		return "error"
	}
	return "exit 0"
}

func (s *ompSession) handleExtensionUI(raw json.RawMessage) error {
	var ev struct {
		ID     string `json:"id"`
		Method string `json:"method"`
		Title  string `json:"title"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return nil
	}
	if ev.ID != "" {
		_ = s.client.Send(map[string]any{
			"type":      "extension_ui_response",
			"id":        ev.ID,
			"cancelled": true,
		})
	}
	diag := "omp extension UI request denied"
	if ev.Method != "" {
		diag += " method=" + redact.Bounded(ev.Method, 64)
	}
	if ev.Title != "" {
		diag += " title=" + redact.Bounded(ev.Title, maxOmpDiagnosticChars)
	}
	s.a.log("warning", diag)
	return nil
}

func (s *ompSession) logNotice(raw json.RawMessage) {
	var ev struct {
		Level   string `json:"level"`
		Source  string `json:"source"`
		Message string `json:"message"`
	}
	if err := json.Unmarshal(raw, &ev); err != nil {
		return
	}
	level := "warning"
	switch ev.Level {
	case "info":
		level = "info"
	case "error":
		level = "error"
	}
	msg := "omp notice"
	if ev.Source != "" {
		msg += " source=" + redact.Bounded(ev.Source, 64)
	}
	if ev.Message != "" {
		msg += ": " + redact.Bounded(ev.Message, maxOmpDiagnosticChars)
	}
	s.a.log(level, msg)
}

func (s *ompSession) handleAgentEnd() error {
	resp, err := s.client.Request(s.a.ctx, "get_state", nil)
	if err != nil {
		if s.a.ctx.Err() != nil || s.a.isStopping() {
			return errStopped
		}
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return ompExitedError(s.proc)
		}
		return fmt.Errorf("omp get_state: %w", err)
	}
	if !resp.Success {
		s.a.log("warning", "omp get_state failed: "+ompCommandError(resp))
		return nil
	}
	var data struct {
		ContextUsage *struct {
			Tokens        int `json:"tokens"`
			ContextWindow int `json:"contextWindow"`
		} `json:"contextUsage"`
	}
	if err := json.Unmarshal(resp.Data, &data); err != nil {
		s.a.log("warning", "omp get_state returned malformed data")
		return nil
	}
	if data.ContextUsage == nil {
		return nil
	}
	tokens := data.ContextUsage.Tokens
	window := data.ContextUsage.ContextWindow
	if tokens <= 0 && window <= 0 {
		return nil
	}
	return s.a.updateOmpRunning(func(rec *model.WorkerRecord) {
		if window > 0 {
			rec.ContextWindow = window
		}
		if tokens > 0 {
			rec.UsageState.Context = tokens
		}
	})
}

func (s *ompSession) handlePromptResult(raw json.RawMessage) error {
	pr, err := parsePromptResult(raw)
	if err != nil {
		return fmt.Errorf("omp prompt_result: %w", err)
	}
	if s.activePromptID != "" && pr.ID != "" && pr.ID != s.activePromptID {
		return nil
	}
	switch pr.Status {
	case "completed":
		done, err := s.completePrompt()
		if err != nil {
			return err
		}
		if done {
			return errOmpDone
		}
		return nil
	case "aborted":
		s.stopProcess()
		s.a.finishOmpCancelled()
		s.done = true
		return nil
	case "error":
		msg := strings.TrimSpace(pr.errorMessage())
		if msg == "" {
			msg = "omp prompt failed"
		}
		return errors.New(msg)
	default:
		return fmt.Errorf("omp prompt failed with status %q", pr.Status)
	}
}
