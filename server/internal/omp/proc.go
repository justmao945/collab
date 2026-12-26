package omp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"syscall"
	"time"
)

// Response is a correlated omp RPC command response.
type Response struct {
	ID      string
	Command string
	Success bool
	Code    string
	Error   string
	Data    json.RawMessage
}

type rawResponse struct {
	ID      string          `json:"id"`
	Type    string          `json:"type"`
	Command string          `json:"command"`
	Success bool            `json:"success"`
	Code    string          `json:"code"`
	Error   json.RawMessage `json:"error"`
	Data    json.RawMessage `json:"data"`
}

func errorText(raw json.RawMessage) string {
	if len(raw) == 0 {
		return ""
	}
	var s string
	if err := json.Unmarshal(raw, &s); err == nil {
		return s
	}
	var obj struct {
		Message string `json:"message"`
		Error   string `json:"error"`
	}
	if err := json.Unmarshal(raw, &obj); err == nil {
		if obj.Message != "" {
			return obj.Message
		}
		if obj.Error != "" {
			return obj.Error
		}
	}
	return string(raw)
}

type procOptions struct {
	Path    string
	Args    []string
	Cwd     string
	Env     []string
	OnEvent func(raw json.RawMessage)
	OnExit  func(p *ompProc, err error)
	OnLog   func(level, message string)
}

type ompProc struct {
	opts procOptions

	cmd    *exec.Cmd
	stdin  *os.File
	stdout io.ReadCloser
	stderr io.ReadCloser

	writeMu sync.Mutex
	mu      sync.Mutex
	pending map[string]chan Response
	closed  bool
	exitErr error
	done    chan struct{}
	seq     int64

	assembler FrameAssembler

	stderrMu   sync.Mutex
	stderrTail []string
}

func startProc(opts procOptions) (*ompProc, error) {
	cmd := exec.Command(opts.Path, opts.Args...)
	cmd.Dir = opts.Cwd
	if len(opts.Env) > 0 {
		cmd.Env = opts.Env
	} else {
		cmd.Env = os.Environ()
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	stdinR, stdinW, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	stdoutR, stdoutW, err := os.Pipe()
	if err != nil {
		stdinR.Close()
		stdinW.Close()
		return nil, err
	}
	stderrR, stderrW, err := os.Pipe()
	if err != nil {
		stdinR.Close()
		stdinW.Close()
		stdoutR.Close()
		stdoutW.Close()
		return nil, err
	}
	cmd.Stdin = stdinR
	cmd.Stdout = stdoutW
	cmd.Stderr = stderrW
	if err := cmd.Start(); err != nil {
		stdinR.Close()
		stdinW.Close()
		stdoutR.Close()
		stdoutW.Close()
		stderrR.Close()
		stderrW.Close()
		return nil, err
	}
	stdinR.Close()
	stdoutW.Close()
	stderrW.Close()

	p := &ompProc{
		opts:    opts,
		cmd:     cmd,
		stdin:   stdinW,
		stdout:  stdoutR,
		stderr:  stderrR,
		pending: map[string]chan Response{},
		done:    make(chan struct{}),
	}
	go p.readStderr()
	go p.readStdout()
	return p, nil
}

func (p *ompProc) readStderr() {
	reader := bufio.NewReaderSize(p.stderr, 64*1024)
	for {
		line, err := reader.ReadString('\n')
		line = strings.TrimSpace(line)
		if line != "" {
			if len(line) > 500 {
				line = line[:500] + "…"
			}
			p.stderrMu.Lock()
			p.stderrTail = append(p.stderrTail, line)
			if len(p.stderrTail) > 40 {
				p.stderrTail = p.stderrTail[len(p.stderrTail)-40:]
			}
			p.stderrMu.Unlock()
			if p.opts.OnLog != nil {
				p.opts.OnLog("info", "omp stderr: "+line)
			}
		}
		if err != nil {
			return
		}
	}
}

func (p *ompProc) stderrSummary() string {
	p.stderrMu.Lock()
	defer p.stderrMu.Unlock()
	if len(p.stderrTail) == 0 {
		return ""
	}
	start := len(p.stderrTail) - 5
	if start < 0 {
		start = 0
	}
	return strings.Join(p.stderrTail[start:], " | ")
}

func (p *ompProc) readStdout() {
	sc := bufio.NewScanner(p.stdout)
	sc.Buffer(make([]byte, 64*1024), 2<<20)
	var scanErr error
	for sc.Scan() {
		line := append([]byte(nil), sc.Bytes()...)
		if len(strings.TrimSpace(string(line))) == 0 {
			continue
		}
		frame, ok, err := p.assembler.Push(line)
		if err != nil {
			scanErr = fmt.Errorf("omp protocol error: %w", err)
			break
		}
		if !ok {
			continue
		}
		p.dispatch(frame)
	}
	if scanErr == nil {
		if err := sc.Err(); err != nil {
			scanErr = fmt.Errorf("read omp stdout: %w", err)
		}
	}
	if scanErr != nil {
		if p.opts.OnLog != nil {
			p.opts.OnLog("error", scanErr.Error())
		}
		p.signalGroup(syscall.SIGKILL)
	}
	waitErr := p.cmd.Wait()
	if waitErr == nil && scanErr == nil {
		waitErr = errors.New("omp exited")
	}
	if scanErr != nil {
		waitErr = fmt.Errorf("%w (stderr: %s)", scanErr, p.stderrSummary())
	} else if waitErr != nil {
		stderr := p.stderrSummary()
		if stderr != "" {
			waitErr = fmt.Errorf("%w (stderr: %s)", waitErr, stderr)
		}
	}
	p.finish(waitErr)
	_ = p.stdout.Close()
	_ = p.stderr.Close()
}

func (p *ompProc) dispatch(frame json.RawMessage) {
	var probe struct {
		Type      string `json:"type"`
		ID        string `json:"id"`
		Command   string `json:"command"`
		IDPresent bool   `json:"-"`
	}
	if err := json.Unmarshal(frame, &probe); err != nil {
		return
	}
	if probe.Type == "response" {
		var rr rawResponse
		if err := json.Unmarshal(frame, &rr); err != nil {
			return
		}
		resp := Response{
			ID:      rr.ID,
			Command: rr.Command,
			Success: rr.Success,
			Code:    rr.Code,
			Error:   errorText(rr.Error),
			Data:    rr.Data,
		}
		p.mu.Lock()
		ch := p.pending[rr.ID]
		delete(p.pending, rr.ID)
		p.mu.Unlock()
		if ch != nil {
			select {
			case ch <- resp:
			default:
			}
		}
		return
	}
	if p.opts.OnEvent != nil {
		p.opts.OnEvent(frame)
	}
}

func (p *ompProc) finish(err error) {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	p.exitErr = err
	close(p.done)
	pending := p.pending
	p.pending = map[string]chan Response{}
	p.mu.Unlock()
	for _, ch := range pending {
		select {
		case ch <- Response{Success: false, Error: "omp process exited", Code: "process_exited"}:
		default:
		}
	}
	if p.opts.OnExit != nil {
		p.opts.OnExit(p, err)
	}
}

// Call sends one JSON command line and waits for the correlated response.
func (p *ompProc) Call(ctx context.Context, cmdType string, fields map[string]any) (Response, error) {
	return p.CallWithID(ctx, "", cmdType, fields)
}

// CallWithID is Call with a caller-chosen correlation id (used for prompt
// generations so events can be correlated even if they arrive early).
func (p *ompProc) CallWithID(ctx context.Context, id, cmdType string, fields map[string]any) (Response, error) {
	p.mu.Lock()
	if p.closed {
		err := p.exitErr
		p.mu.Unlock()
		if err == nil {
			err = errors.New("omp process closed")
		}
		return Response{}, err
	}
	if id == "" {
		p.seq++
		id = fmt.Sprintf("c%d", p.seq)
	}
	p.mu.Unlock()

	msg := map[string]any{"id": id, "type": cmdType}
	for k, v := range fields {
		msg[k] = v
	}
	line, err := json.Marshal(msg)
	if err != nil {
		return Response{}, err
	}
	line = append(line, '\n')
	ch := make(chan Response, 1)
	p.mu.Lock()
	if p.closed {
		err := p.exitErr
		p.mu.Unlock()
		if err == nil {
			err = errors.New("omp process closed")
		}
		return Response{}, err
	}
	p.pending[id] = ch
	p.mu.Unlock()
	cleanup := func() {
		p.mu.Lock()
		delete(p.pending, id)
		p.mu.Unlock()
	}
	p.writeMu.Lock()
	_ = p.stdin.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, werr := p.stdin.Write(line)
	_ = p.stdin.SetWriteDeadline(time.Time{})
	p.writeMu.Unlock()
	if werr != nil {
		cleanup()
		p.signalGroup(syscall.SIGKILL)
		return Response{}, fmt.Errorf("write omp command: %w", werr)
	}
	select {
	case resp := <-ch:
		if resp.Code == "process_exited" && !resp.Success {
			return resp, fmt.Errorf("%s", resp.Error)
		}
		return resp, nil
	case <-p.done:
		cleanup()
		p.mu.Lock()
		err := p.exitErr
		p.mu.Unlock()
		if err == nil {
			err = errors.New("omp process exited")
		}
		return Response{}, err
	case <-ctx.Done():
		cleanup()
		return Response{}, fmt.Errorf("waiting for omp %s: %w", cmdType, ctx.Err())
	}
}

// CloseStdin asks omp to drain and exit cleanly.
func (p *ompProc) CloseStdin() {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	if p.stdin != nil {
		_ = p.stdin.Close()
	}
}

func (p *ompProc) signalGroup(sig syscall.Signal) {
	p.mu.Lock()
	pid := 0
	if p.cmd != nil && p.cmd.Process != nil {
		pid = p.cmd.Process.Pid
	}
	p.mu.Unlock()
	if pid > 0 {
		_ = syscall.Kill(-pid, sig)
	}
}

// Wait waits for process exit or context cancellation.
func (p *ompProc) Wait(ctx context.Context) error {
	select {
	case <-p.done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// StopGracefully closes stdin, then escalates SIGTERM and SIGKILL.
func (p *ompProc) StopGracefully(grace time.Duration) {
	p.CloseStdin()
	ctx, cancel := context.WithTimeout(context.Background(), grace)
	defer cancel()
	if err := p.Wait(ctx); err == nil {
		return
	}
	p.signalGroup(syscall.SIGTERM)
	ctx2, cancel2 := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel2()
	if err := p.Wait(ctx2); err == nil {
		return
	}
	p.signalGroup(syscall.SIGKILL)
	ctx3, cancel3 := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel3()
	_ = p.Wait(ctx3)
}

// KillNow force-kills the whole process group.
func (p *ompProc) KillNow() {
	p.signalGroup(syscall.SIGKILL)
	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	_ = p.Wait(ctx)
}

// Done returns a channel closed on process exit.
func (p *ompProc) Done() <-chan struct{} {
	return p.done
}

// ExitErr returns the exit error after Done is closed.
func (p *ompProc) ExitErr() error {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.exitErr
}

// PID returns the process pid.
func (p *ompProc) PID() int {
	if p.cmd == nil || p.cmd.Process == nil {
		return 0
	}
	return p.cmd.Process.Pid
}
