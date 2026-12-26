// Command fakeomp is a deterministic fake of omp's RPC protocol used by tests
// and the single-binary smoke test. It is never included in the server binary.
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"
)

type writer struct {
	mu sync.Mutex
}

func (w *writer) frame(v any) {
	b, _ := json.Marshal(v)
	w.mu.Lock()
	fmt.Fprintln(os.Stdout, string(b))
	w.mu.Unlock()
}

func (w *writer) response(id, command string, success bool, data any, errMsg string) {
	m := map[string]any{"id": id, "type": "response", "command": command, "success": success}
	if data != nil {
		m["data"] = data
	}
	if errMsg != "" {
		m["error"] = errMsg
	}
	w.frame(m)
}

type run struct {
	id      string
	brief   string
	abortCh chan struct{}
	steerCh chan string
	once    sync.Once
}

func (r *run) abort() {
	r.once.Do(func() { close(r.abortCh) })
}

type state struct {
	w        *writer
	mu       sync.Mutex
	current  *run
	session  string
	tools    string
	protocol int
}

func main() {
	if os.Getenv("FAKE_OMP_START_FAIL") == "1" {
		fmt.Fprintln(os.Stderr, "No API key for provider/fake (simulated missing auth)")
		os.Exit(1)
	}
	st := &state{w: &writer{}, session: "unknown", protocol: 1}
	for _, a := range os.Args[1:] {
		if strings.HasPrefix(a, "--session-id=") {
			st.session = strings.TrimPrefix(a, "--session-id=")
		}
		if strings.HasPrefix(a, "--tools=") {
			st.tools = strings.TrimPrefix(a, "--tools=")
		}
	}
	st.w.frame(map[string]any{
		"type":                           "ready",
		"protocolVersion":                1,
		"supportedProtocolVersions":      []int{1, 2},
		"maxFrameBytes":                  1048576,
		"maxReassembledFrameBytes":       67108864,
		"supportsBashExcludeFromContext": true,
	})
	st.w.frame(map[string]any{"type": "advisor_cost_changed"})
	st.w.frame(map[string]any{"type": "extension_ui_request", "id": "ui-1", "method": "notify", "message": "ignored"})

	sc := bufio.NewScanner(os.Stdin)
	sc.Buffer(make([]byte, 64*1024), 2<<20)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		var cmd map[string]any
		if err := json.Unmarshal([]byte(line), &cmd); err != nil {
			st.w.frame(map[string]any{"id": "", "type": "response", "command": "parse", "success": false, "error": err.Error()})
			continue
		}
		st.handle(cmd)
	}
}

func str(m map[string]any, k string) string {
	v, _ := m[k].(string)
	return v
}

func (s *state) handle(cmd map[string]any) {
	id := str(cmd, "id")
	typ := str(cmd, "type")
	switch typ {
	case "negotiate_protocol":
		if cmd["protocolVersion"] == float64(2) {
			s.mu.Lock()
			s.protocol = 2
			s.mu.Unlock()
			s.w.response(id, typ, true, map[string]any{"protocolVersion": 2}, "")
		} else {
			s.w.response(id, typ, false, nil, "Unsupported RPC protocol version")
		}
	case "get_state":
		s.w.response(id, typ, true, map[string]any{
			"sessionId": s.session, "isStreaming": false, "isSettled": true,
			"dumpTools": strings.Split(s.tools, ","),
		}, "")
	case "prompt":
		brief := str(cmd, "message")
		s.w.response(id, typ, true, map[string]any{"agentInvoked": true}, "")
		r := &run{id: id, brief: brief, abortCh: make(chan struct{}), steerCh: make(chan string, 8)}
		s.mu.Lock()
		s.current = r
		s.mu.Unlock()
		go s.runPrompt(r)
	case "steer":
		msg := str(cmd, "message")
		s.mu.Lock()
		r := s.current
		s.mu.Unlock()
		if r != nil {
			select {
			case r.steerCh <- msg:
			default:
			}
		}
		s.w.response(id, typ, true, nil, "")
	case "abort":
		s.mu.Lock()
		r := s.current
		s.mu.Unlock()
		if r != nil {
			r.abort()
		}
		s.w.response(id, typ, true, nil, "")
	case "open_session":
		s.w.response(id, typ, true, map[string]any{"cancelled": false, "resumed": true, "sessionId": s.session}, "")
	default:
		s.w.response(id, typ, false, nil, "unsupported command in fake omp: "+typ)
	}
}

func (s *state) finish(r *run, status string, result string, errMsg string, settledNow bool) {
	s.mu.Lock()
	if s.current == r {
		s.current = nil
	}
	s.mu.Unlock()
	pr := map[string]any{
		"type": "prompt_result", "id": r.id, "status": status,
		"agentInvoked": true, "sessionSettled": settledNow,
	}
	if errMsg != "" {
		pr["error"] = map[string]any{"message": errMsg}
	}
	if result != "" {
		s.w.frame(map[string]any{"type": "agent_end", "messages": []any{assistantMessage(result)}})
	}
	s.w.frame(pr)
	if !settledNow {
		time.Sleep(80 * time.Millisecond)
		s.w.frame(map[string]any{"type": "session_settled"})
	} else {
		s.w.frame(map[string]any{"type": "session_settled"})
	}
}

func assistantMessage(text string) map[string]any {
	return map[string]any{
		"role":      "assistant",
		"content":   []any{map[string]any{"type": "text", "text": text}},
		"timestamp": time.Now().UnixMilli(),
	}
}

func (s *state) runPrompt(r *run) {
	brief := r.brief
	time.Sleep(10 * time.Millisecond)
	s.w.frame(map[string]any{"type": "agent_start"})
	s.w.frame(map[string]any{"type": "turn_start"})
	s.w.frame(map[string]any{"type": "message_start", "message": assistantMessage("working")})

	if strings.Contains(brief, "WAIT_STEER") {
		select {
		case msg := <-r.steerCh:
			s.w.frame(map[string]any{"type": "message_start", "message": map[string]any{
				"role": "user", "steering": true, "content": []any{map[string]any{"type": "text", "text": msg}},
			}})
			s.w.frame(map[string]any{"type": "message_end", "message": map[string]any{
				"role": "user", "steering": true, "content": []any{map[string]any{"type": "text", "text": msg}},
			}})
			s.finish(r, "completed", "done: "+msg, "", true)
		case <-r.abortCh:
			s.finish(r, "aborted", "", "", true)
		case <-time.After(8 * time.Second):
			s.finish(r, "error", "", "fake timeout waiting for steer", true)
		}
		return
	}
	if strings.Contains(brief, "WAIT_ABORT") {
		<-r.abortCh
		s.finish(r, "aborted", "", "", true)
		return
	}
	if strings.Contains(brief, "FAIL") {
		s.finish(r, "error", "", "fake provider failure", true)
		return
	}
	if strings.Contains(brief, "DEFER_SETTLE") {
		s.finish(r, "completed", "deferred result", "", false)
		return
	}
	if idx := strings.Index(brief, "WRITE:"); idx >= 0 {
		path := strings.Fields(brief[idx+len("WRITE:"):])
		if len(path) > 0 {
			s.w.frame(map[string]any{"type": "tool_execution_start", "toolName": "write", "args": map[string]any{"path": path[0]}})
			s.w.frame(map[string]any{"type": "tool_execution_end", "toolName": "write"})
		}
	}
	time.Sleep(20 * time.Millisecond)
	s.finish(r, "completed", "Result for: "+brief, "", true)
}
