package mcp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const (
	maxMCPStderrBytes = 8 << 10
	stdioCloseGrace   = 5 * time.Second
)

type tailBuffer struct {
	mu    sync.Mutex
	limit int
	buf   []byte
}

func newTailBuffer(limit int) *tailBuffer { return &tailBuffer{limit: limit} }

func (t *tailBuffer) Write(p []byte) (int, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.limit <= 0 {
		return len(p), nil
	}
	if len(p) >= t.limit {
		t.buf = append(t.buf[:0], p[len(p)-t.limit:]...)
		return len(p), nil
	}
	t.buf = append(t.buf, p...)
	if len(t.buf) > t.limit {
		t.buf = append(t.buf[:0], t.buf[len(t.buf)-t.limit:]...)
	}
	return len(p), nil
}

func (t *tailBuffer) String() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return string(t.buf)
}

type rpcWait struct {
	result json.RawMessage
	err    error
}

type stdioTransport struct {
	id       string
	cmd      *exec.Cmd
	pid      int
	stdin    *os.File
	stdout   *os.File
	stderr   *os.File
	stderrB  *tailBuffer
	redactor *Redactor
	logf     func(level, source, message string)

	nextID  atomic.Int64
	timeout time.Duration
	writeMu sync.Mutex

	mu      sync.Mutex
	pending map[int64]chan rpcWait
	closed  bool

	exitMu  sync.Mutex
	exitErr error
	exited  chan struct{}

	stderrDone chan struct{}
	closeOnce  sync.Once
	logOnce    sync.Once
}

func startStdioTransport(id, command string, args []string, env map[string]string, cwd string, timeout time.Duration, redactor *Redactor, logf func(level, source, message string)) (*stdioTransport, error) {
	inR, inW, err := os.Pipe()
	if err != nil {
		return nil, fmt.Errorf("stdio stdin pipe: %w", err)
	}
	outR, outW, err := os.Pipe()
	if err != nil {
		inR.Close()
		inW.Close()
		return nil, fmt.Errorf("stdio stdout pipe: %w", err)
	}
	errR, errW, err := os.Pipe()
	if err != nil {
		inR.Close()
		inW.Close()
		outR.Close()
		outW.Close()
		return nil, fmt.Errorf("stdio stderr pipe: %w", err)
	}
	cmd := exec.Command(command, args...)
	cmd.Dir = cwd
	cmd.Env = ChildEnvironment(env)
	cmd.Stdin = inR
	cmd.Stdout = outW
	cmd.Stderr = errW
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := cmd.Start(); err != nil {
		inR.Close()
		inW.Close()
		outR.Close()
		outW.Close()
		errR.Close()
		errW.Close()
		return nil, fmt.Errorf("start stdio server: %w", err)
	}
	inR.Close()
	outW.Close()
	errW.Close()
	t := &stdioTransport{
		id: id, cmd: cmd, pid: cmd.Process.Pid,
		stdin: inW, stdout: outR, stderr: errR,
		stderrB:  newTailBuffer(maxMCPStderrBytes),
		redactor: redactor, logf: logf, timeout: timeout,
		pending:    map[int64]chan rpcWait{},
		exited:     make(chan struct{}),
		stderrDone: make(chan struct{}),
	}
	go func() {
		_, _ = io.Copy(t.stderrB, errR)
		_ = errR.Close()
		close(t.stderrDone)
	}()
	go t.readLoop()
	go t.waitLoop()
	return t, nil
}

func (t *stdioTransport) waitLoop() {
	waitErr := t.cmd.Wait()
	t.exitMu.Lock()
	t.exitErr = waitErr
	t.exitMu.Unlock()
	close(t.exited)
	t.failPending(errors.New("MCP server process exited"))
	t.logStderr()
}

func (t *stdioTransport) readLoop() {
	reader := bufio.NewReaderSize(t.stdout, 64<<10)
	for {
		line, err := readLineLimited(reader, maxRPCResponseBytes)
		if len(line) > 0 {
			t.handleLine(line)
		}
		if err != nil {
			if !errors.Is(err, io.EOF) {
				t.markClosed(err)
			}
			return
		}
	}
}

func (t *stdioTransport) handleLine(line []byte) {
	trimmed := trimSpaceBytes(line)
	if len(trimmed) == 0 {
		return
	}
	env, err := decodeRPCEnvelope(trimmed)
	if err != nil {
		return
	}
	if env.Method != "" {
		return
	}
	id, ok := rpcIDInt64(env.ID)
	if !ok {
		return
	}
	t.mu.Lock()
	ch := t.pending[id]
	delete(t.pending, id)
	t.mu.Unlock()
	if ch == nil {
		return
	}
	if env.Error != nil {
		ch <- rpcWait{err: env.Error}
		return
	}
	ch <- rpcWait{result: env.Result}
}

func trimSpaceBytes(b []byte) []byte {
	for len(b) > 0 && (b[0] == ' ' || b[0] == '\t' || b[0] == '\r' || b[0] == '\n') {
		b = b[1:]
	}
	for len(b) > 0 {
		last := b[len(b)-1]
		if last == ' ' || last == '\t' || last == '\r' || last == '\n' {
			b = b[:len(b)-1]
			continue
		}
		break
	}
	return b
}

func (t *stdioTransport) Call(ctx context.Context, method string, params any) (json.RawMessage, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if t.timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, t.timeout)
		defer cancel()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	id := t.nextID.Add(1)
	line, err := encodeRequest(id, method, params)
	if err != nil {
		return nil, err
	}
	ch := make(chan rpcWait, 1)
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return nil, errors.New("MCP server process is not running")
	}
	t.pending[id] = ch
	t.mu.Unlock()
	if err := t.writeLine(line); err != nil {
		t.removePending(id)
		t.markClosed(err)
		return nil, err
	}
	select {
	case w := <-ch:
		return w.result, w.err
	case <-ctx.Done():
		t.removePending(id)
		return nil, ctx.Err()
	case <-t.exited:
		select {
		case w := <-ch:
			return w.result, w.err
		default:
		}
		t.removePending(id)
		return nil, errors.New("MCP server process exited")
	}
}

func (t *stdioTransport) Notify(ctx context.Context, method string, params any) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if t.timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, t.timeout)
		defer cancel()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	line, err := encodeNotification(method, params)
	if err != nil {
		return err
	}
	t.mu.Lock()
	closed := t.closed
	t.mu.Unlock()
	if closed {
		return errors.New("MCP server process is not running")
	}
	if err := t.writeLine(line); err != nil {
		t.markClosed(err)
		return err
	}
	return nil
}

func (t *stdioTransport) writeLine(line []byte) error {
	t.writeMu.Lock()
	defer t.writeMu.Unlock()
	if _, err := t.stdin.Write(append(line, '\n')); err != nil {
		return err
	}
	return nil
}

func (t *stdioTransport) removePending(id int64) {
	t.mu.Lock()
	delete(t.pending, id)
	t.mu.Unlock()
}

func (t *stdioTransport) failPending(err error) {
	t.mu.Lock()
	pending := t.pending
	t.pending = map[int64]chan rpcWait{}
	t.mu.Unlock()
	for _, ch := range pending {
		select {
		case ch <- rpcWait{err: err}:
		default:
		}
	}
}

func (t *stdioTransport) markClosed(err error) {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return
	}
	t.closed = true
	t.mu.Unlock()
	t.failPending(err)
}

func (t *stdioTransport) Healthy() bool {
	t.mu.Lock()
	closed := t.closed
	t.mu.Unlock()
	if closed {
		return false
	}
	select {
	case <-t.exited:
		return false
	default:
		return true
	}
}

func (t *stdioTransport) isExited() bool {
	select {
	case <-t.exited:
		return true
	default:
		return false
	}
}

func (t *stdioTransport) signalGroup(sig syscall.Signal) {
	if t.pid > 0 {
		_ = syscall.Kill(-t.pid, sig)
	}
}

func (t *stdioTransport) waitExit(timeout time.Duration) {
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case <-t.exited:
	case <-timer.C:
	}
}

func (t *stdioTransport) Close() {
	t.closeOnce.Do(func() {
		t.mu.Lock()
		t.closed = true
		t.mu.Unlock()
		_ = t.stdin.Close()
		if !t.isExited() {
			t.signalGroup(syscall.SIGTERM)
			t.waitExit(stdioCloseGrace)
		}
		if !t.isExited() {
			t.signalGroup(syscall.SIGKILL)
			t.waitExit(stdioCloseGrace)
		}
		_ = t.stdout.Close()
		t.failPending(errors.New("MCP server closed"))
		t.logStderr()
	})
}

func (t *stdioTransport) logStderr() {
	t.logOnce.Do(func() {
		if t.logf == nil {
			return
		}
		select {
		case <-t.stderrDone:
		case <-time.After(200 * time.Millisecond):
		}
		text := t.stderrB.String()
		if text == "" {
			return
		}
		t.logf("warning", "mcp", fmt.Sprintf("server %s stderr: %s", t.id, t.redactor.Apply(text)))
	})
}
