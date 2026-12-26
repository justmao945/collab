package omp

import (
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
)

func rawString(m map[string]json.RawMessage, key string) string {
	raw, ok := m[key]
	if !ok || len(raw) == 0 {
		return ""
	}
	var s string
	if err := json.Unmarshal(raw, &s); err == nil {
		return s
	}
	return ""
}

func extractContent(raw json.RawMessage) string {
	if len(raw) == 0 {
		return ""
	}
	var s string
	if err := json.Unmarshal(raw, &s); err == nil {
		return s
	}
	var blocks []struct {
		Type string `json:"type"`
		Text string `json:"text"`
	}
	if err := json.Unmarshal(raw, &blocks); err != nil {
		return ""
	}
	var texts []string
	for _, b := range blocks {
		if b.Type == "text" && b.Text != "" {
			texts = append(texts, b.Text)
		}
	}
	return strings.Join(texts, "\n")
}

func (r *Runner) handleEvent(raw json.RawMessage) {
	var m map[string]json.RawMessage
	if err := json.Unmarshal(raw, &m); err != nil {
		return
	}
	typ := rawString(m, "type")
	switch typ {
	case "ready":
		var info readyInfo
		_ = json.Unmarshal(m["protocolVersion"], &info.version)
		_ = json.Unmarshal(m["supportedProtocolVersions"], &info.supported)
		r.mu.Lock()
		ch := r.readyCh
		r.mu.Unlock()
		if ch != nil {
			select {
			case ch <- info:
			default:
			}
		}
	case "prompt_result":
		r.handlePromptResult(m)
	case "session_settled":
		r.handleSessionSettled()
	case "agent_start":
		r.mu.Lock()
		if r.currentGen != nil && r.currentGen.active {
			if r.rec.CurrentActivity != "Thinking" {
				r.rec.CurrentActivity = "Thinking"
				r.saveLocked()
			}
		}
		r.mu.Unlock()
	case "turn_start":
		r.mu.Lock()
		if r.currentGen != nil && r.currentGen.active {
			r.rec.Turn++
			if r.rec.CurrentActivity != "Thinking" {
				r.rec.CurrentActivity = "Thinking"
			}
			r.saveLocked()
		}
		r.mu.Unlock()
	case "message_start", "message_end":
		r.handleMessage(typ, m)
	case "agent_end":
		r.handleAgentEnd(m)
	case "tool_execution_start":
		r.handleToolStart(m)
	case "tool_execution_end":
		r.mu.Lock()
		if r.currentGen != nil && r.currentGen.active && r.rec.CurrentActivity != "Thinking" {
			r.rec.CurrentActivity = "Thinking"
			r.saveLocked()
		}
		r.mu.Unlock()
	case "turn_end":
		r.mu.Lock()
		if r.currentGen != nil && r.currentGen.active && r.rec.CurrentActivity != "Thinking" {
			r.rec.CurrentActivity = "Thinking"
			r.saveLocked()
		}
		r.mu.Unlock()
	case "notice", "extension_error", "rpc_frame_error":
		msg := rawString(m, "message")
		if msg == "" {
			msg = rawString(m, "error")
		}
		if msg != "" {
			r.log("warning", typ+": "+msg)
		}
	}
}

func (r *Runner) handlePromptResult(m map[string]json.RawMessage) {
	var pr struct {
		ID             string          `json:"id"`
		Status         string          `json:"status"`
		SessionSettled bool            `json:"sessionSettled"`
		Error          json.RawMessage `json:"error"`
	}
	if err := json.Unmarshal(mustMarshal(m), &pr); err != nil {
		return
	}
	r.mu.Lock()
	g := r.currentGen
	if g == nil || !g.active || pr.ID != g.rpcID {
		r.mu.Unlock()
		return
	}
	if g.promptResultSeen {
		r.mu.Unlock()
		return
	}
	g.promptResultSeen = true
	g.resultStatus = pr.Status
	if len(pr.Error) > 0 && string(pr.Error) != "null" {
		g.promptErr = errorText(pr.Error)
	}
	if pr.SessionSettled {
		g.settledSeen = true
	}
	if g.settledSeen {
		r.finalizeLocked(g, nil)
	}
	r.mu.Unlock()
}

func mustMarshal(m map[string]json.RawMessage) []byte {
	b, _ := json.Marshal(m)
	return b
}

func (r *Runner) handleSessionSettled() {
	r.mu.Lock()
	g := r.currentGen
	// Only the settle following a prompt_result completes the generation;
	// prompt_result itself carries sessionSettled when already settled. This
	// prevents a stale settle from an aborted generation finalizing a new one.
	if g != nil && g.active && g.promptResultSeen {
		g.settledSeen = true
		r.finalizeLocked(g, nil)
	}
	r.mu.Unlock()
}

func (r *Runner) handleMessage(typ string, m map[string]json.RawMessage) {
	var msg struct {
		Role     string          `json:"role"`
		Steering bool            `json:"steering"`
		Content  json.RawMessage `json:"content"`
	}
	if err := json.Unmarshal(m["message"], &msg); err != nil {
		return
	}
	text := extractContent(msg.Content)
	var applied []*pendingSteer
	r.mu.Lock()
	g := r.currentGen
	if g == nil || !g.active {
		r.mu.Unlock()
		return
	}
	switch msg.Role {
	case "assistant":
		if typ == "message_end" && strings.TrimSpace(text) != "" {
			g.lastAssistant = text
		}
		if typ == "message_start" && r.rec.CurrentActivity != "Responding" {
			r.rec.CurrentActivity = "Responding"
			r.saveLocked()
		}
	case "user":
		if msg.Steering && typ == "message_start" {
			for i, ps := range r.pendingSteer {
				if strings.TrimSpace(ps.message) == strings.TrimSpace(text) && !ps.applied {
					ps.applied = true
					applied = append(applied, ps)
					if ps.accepted {
						r.pendingSteer = append(r.pendingSteer[:i], r.pendingSteer[i+1:]...)
					}
					break
				}
			}
		}
	}
	r.mu.Unlock()
	for _, ps := range applied {
		r.mu.Lock()
		accepted := ps.accepted
		r.mu.Unlock()
		if accepted && r.cfg.OnSteerApplied != nil {
			r.cfg.OnSteerApplied(r.rec.ID, ps.requestID)
		}
	}
}

func (r *Runner) handleAgentEnd(m map[string]json.RawMessage) {
	var ae struct {
		Messages []struct {
			Role    string          `json:"role"`
			Content json.RawMessage `json:"content"`
		} `json:"messages"`
	}
	if err := json.Unmarshal(mustMarshal(m), &ae); err == nil {
		for i := len(ae.Messages) - 1; i >= 0; i-- {
			if ae.Messages[i].Role == "assistant" {
				if text := extractContent(ae.Messages[i].Content); strings.TrimSpace(text) != "" {
					r.mu.Lock()
					if r.currentGen != nil && r.currentGen.active {
						r.currentGen.lastAssistant = text
					}
					r.mu.Unlock()
				}
				break
			}
		}
	}
	r.mu.Lock()
	if r.currentGen != nil && r.currentGen.active && r.rec.CurrentActivity != "" {
		r.rec.CurrentActivity = ""
		r.saveLocked()
	}
	r.mu.Unlock()
}

func (r *Runner) handleToolStart(m map[string]json.RawMessage) {
	tool := rawString(m, "toolName")
	activity := "Running " + tool
	changed := false
	var newPath string
	r.mu.Lock()
	if r.currentGen == nil || !r.currentGen.active {
		r.mu.Unlock()
		return
	}
	var args map[string]json.RawMessage
	_ = json.Unmarshal(m["args"], &args)
	path := rawString(args, "path")
	if path == "" {
		path = rawString(args, "file_path")
	}
	if tool == "edit" || tool == "write" || tool == "ast_edit" {
		if path != "" {
			if p, ok := r.trackPathLocked(path); ok {
				newPath = p
				changed = true
			}
		}
	}
	if r.rec.CurrentActivity != activity {
		r.rec.CurrentActivity = activity
		changed = true
	}
	if changed {
		r.saveLocked()
	}
	r.mu.Unlock()
	if newPath != "" {
		r.log("info", "changed path: "+newPath)
	}
}

func (r *Runner) trackPathLocked(p string) (string, bool) {
	p = strings.TrimSpace(p)
	if p == "" {
		return "", false
	}
	if !filepath.IsAbs(p) {
		p = filepath.Join(r.cfg.ProjectRoot, p)
	}
	p = filepath.Clean(p)
	if rel, err := filepath.Rel(r.cfg.ProjectRoot, p); err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		p = rel
	}
	for _, existing := range r.rec.ChangedPaths {
		if existing == p {
			return "", false
		}
	}
	r.rec.ChangedPaths = append(r.rec.ChangedPaths, p)
	return p, true
}

// finalizeLocked settles the current generation once and updates worker status.
// Caller must hold r.mu.
func (r *Runner) finalizeLocked(g *generation, forceErr error) {
	if g == nil || r.currentGen != g || !g.active {
		return
	}
	g.active = false
	g.closeDone()
	r.currentGen = nil
	r.pendingSteer = nil
	r.rec.CurrentActivity = ""
	proc := r.proc
	park := false
	switch {
	case g.abortRequested:
		r.rec.Status = "cancelled"
		r.rec.Result = ""
		r.rec.Error = ""
	case forceErr != nil:
		r.rec.Status = "failed"
		r.rec.Error = forceErr.Error()
		r.rec.Result = ""
	case g.resultStatus == "completed":
		r.rec.Status = "idle"
		r.rec.Result = strings.TrimRight(g.lastAssistant, "\n")
		r.rec.Error = ""
		park = true
	case g.resultStatus == "error":
		r.rec.Status = "failed"
		r.rec.Result = ""
		if g.promptErr != "" {
			r.rec.Error = g.promptErr
		} else {
			r.rec.Error = "worker failed"
		}
	case g.resultStatus == "aborted":
		r.rec.Status = "failed"
		r.rec.Result = ""
		r.rec.Error = "omp aborted the run unexpectedly"
	default:
		r.rec.Status = "failed"
		r.rec.Result = ""
		r.rec.Error = "worker ended without a result"
	}
	r.saveLocked()
	r.log("info", fmt.Sprintf("worker %s", r.rec.Status))
	if park && proc != nil {
		go r.park(proc)
	}
}

func (r *Runner) park(proc *ompProc) {
	r.opMu.Lock()
	defer r.opMu.Unlock()
	r.mu.Lock()
	if r.proc != proc || r.rec.Status != "idle" || r.currentGen != nil {
		r.mu.Unlock()
		return
	}
	r.mu.Unlock()
	proc.StopGracefully(r.cfg.ParkGrace)
	r.mu.Lock()
	if r.proc == proc {
		r.proc = nil
	}
	r.mu.Unlock()
	r.log("info", "idle session parked")
}
