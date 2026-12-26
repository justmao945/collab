package omp

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"collab/server/internal/model"
)

var (
	ErrNotRunning = errors.New("worker is not running")
	ErrRPC        = errors.New("omp rpc failed")
)

// RunnerConfig supplies immutable worker snapshots and callbacks.
type RunnerConfig struct {
	ProjectRoot     string
	SessionDir      string
	ProfilePrompt   string
	OMPPath         string
	StartTimeout    time.Duration
	CommandTimeout  time.Duration
	AbortGrace      time.Duration
	ParkGrace       time.Duration
	Save            func(rec *model.WorkerRecord) error
	OnSteerAccepted func(workerID, requestID, message string)
	OnSteerApplied  func(workerID, requestID string)
	Log             func(level, source, message string)
}

type pendingSteer struct {
	requestID string
	message   string
	accepted  bool
	applied   bool
}

type generation struct {
	rpcID            string
	brief            string
	active           bool
	done             chan struct{}
	doneOnce         sync.Once
	abortRequested   bool
	promptResultSeen bool
	settledSeen      bool
	resultStatus     string
	promptErr        string
	lastAssistant    string
}

func (g *generation) closeDone() {
	g.doneOnce.Do(func() { close(g.done) })
}

type readyInfo struct {
	version   int
	supported []int
}

// Runner owns one persistent omp RPC worker session and serializes its commands.
type Runner struct {
	cfg RunnerConfig

	mu   sync.Mutex
	opMu sync.Mutex

	rec          model.WorkerRecord
	proc         *ompProc
	starting     bool
	cancelStart  bool
	shuttingDown bool
	currentGen   *generation
	pendingSteer []*pendingSteer
	readyCh      chan readyInfo
	genSeq       int64
	loggedExit   bool
}

// NewRunner creates a runner for a persisted worker record.
func NewRunner(rec model.WorkerRecord, cfg RunnerConfig) *Runner {
	model.NormalizeWorker(&rec.Worker)
	return &Runner{cfg: cfg, rec: rec, readyCh: make(chan readyInfo, 1)}
}

// Snapshot returns the current worker snapshot.
func (r *Runner) Snapshot() model.Worker {
	r.mu.Lock()
	defer r.mu.Unlock()
	rec := r.rec
	model.NormalizeWorker(&rec.Worker)
	rec.ChangedPaths = append([]string(nil), rec.ChangedPaths...)
	rec.TestEvidence = append([]string(nil), rec.TestEvidence...)
	return rec.Worker
}

func (r *Runner) log(level, msg string) {
	if r.cfg.Log != nil {
		r.cfg.Log(level, "worker", fmt.Sprintf("%s: %s", r.rec.ID, msg))
	}
}

func (r *Runner) saveLocked() {
	if r.cfg.Save == nil {
		return
	}
	if err := r.cfg.Save(&r.rec); err != nil {
		r.log("error", "save worker state: "+err.Error())
	}
}

func toolList(policy string) string {
	if policy == "read_write" {
		return "read,grep,glob,edit,write,bash"
	}
	return "read,grep,glob"
}

func (r *Runner) ompArgs(promptFile string) []string {
	args := []string{
		"--mode=rpc",
		"--no-ui",
		"--cwd=" + r.cfg.ProjectRoot,
		"--session-dir=" + r.cfg.SessionDir,
		"--session-id=" + r.rec.SessionID,
		"--model=" + r.rec.Provider + "/" + r.rec.ModelID,
		"--no-tools",
		"--tools=" + toolList(r.rec.ToolPolicy),
		"--no-extensions",
		"--no-skills",
		"--no-lsp",
		"--no-pty",
		"--no-title",
	}
	if r.rec.Effort != "" {
		args = append(args, "--thinking="+r.rec.Effort)
	}
	if r.rec.ToolPolicy == "read_write" {
		args = append(args, "--auto-approve")
	}
	if promptFile != "" {
		args = append(args, "--append-system-prompt="+promptFile)
	}
	return args
}

func (r *Runner) spawn() (*ompProc, error) {
	if err := os.MkdirAll(r.cfg.SessionDir, 0o700); err != nil {
		return nil, fmt.Errorf("create session dir: %w", err)
	}
	promptFile := ""
	if strings.TrimSpace(r.cfg.ProfilePrompt) != "" {
		promptFile = filepath.Join(r.cfg.SessionDir, "profile-prompt.md")
		if err := os.WriteFile(promptFile, []byte(r.cfg.ProfilePrompt), 0o600); err != nil {
			return nil, fmt.Errorf("write profile prompt: %w", err)
		}
	}
	opts := procOptions{
		Path:    r.cfg.OMPPath,
		Args:    r.ompArgs(promptFile),
		Cwd:     r.cfg.ProjectRoot,
		OnEvent: r.handleEvent,
		OnExit:  r.handleExit,
		OnLog: func(level, message string) {
			if r.cfg.Log != nil {
				r.cfg.Log(level, "omp", fmt.Sprintf("%s: %s", r.rec.ID, message))
			}
		},
	}
	return startProc(opts)
}

// Start begins the initial prompt asynchronously.
func (r *Runner) Start() {
	r.mu.Lock()
	if r.starting || r.shuttingDown || r.rec.Status != "queued" {
		r.mu.Unlock()
		return
	}
	r.starting = true
	r.cancelStart = false
	r.mu.Unlock()

	go func() {
		defer func() {
			r.mu.Lock()
			r.starting = false
			r.mu.Unlock()
		}()
		r.startInitial()
	}()
}

func (r *Runner) startInitial() {
	r.mu.Lock()
	if r.cancelStart || r.shuttingDown || r.rec.Status != "queued" {
		r.mu.Unlock()
		return
	}
	r.readyCh = make(chan readyInfo, 1)
	r.mu.Unlock()

	proc, err := r.spawn()
	if err != nil {
		r.failStartup(err)
		return
	}
	r.mu.Lock()
	if r.cancelStart || r.shuttingDown || r.rec.Status != "queued" {
		r.mu.Unlock()
		proc.KillNow()
		return
	}
	r.proc = proc
	r.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), r.cfg.StartTimeout)
	ready, err := r.waitReady(ctx, proc)
	cancel()
	if err != nil {
		r.mu.Lock()
		cancelled := r.cancelStart || r.shuttingDown || r.rec.Status != "queued"
		r.proc = nil
		r.mu.Unlock()
		proc.KillNow()
		if !cancelled {
			r.failStartup(fmt.Errorf("omp did not become ready: %w", err))
		}
		return
	}
	if err := r.negotiate(proc, ready); err != nil {
		r.mu.Lock()
		cancelled := r.cancelStart || r.shuttingDown || r.rec.Status != "queued"
		r.proc = nil
		r.mu.Unlock()
		proc.KillNow()
		if !cancelled {
			r.failStartup(err)
		}
		return
	}
	r.sendInitialPrompt(proc)
}

func (r *Runner) waitReady(ctx context.Context, proc *ompProc) (readyInfo, error) {
	for {
		select {
		case info := <-r.readyCh:
			return info, nil
		case <-proc.Done():
			err := proc.ExitErr()
			if err == nil {
				err = errors.New("omp exited before ready")
			}
			return readyInfo{}, err
		case <-ctx.Done():
			err := ctx.Err()
			if stderr := proc.stderrSummary(); stderr != "" {
				return readyInfo{}, fmt.Errorf("%w (stderr: %s)", err, stderr)
			}
			return readyInfo{}, err
		}
	}
}

func (r *Runner) negotiate(proc *ompProc, ready readyInfo) error {
	supportsV2 := false
	for _, v := range ready.supported {
		if v == 2 {
			supportsV2 = true
		}
	}
	if !supportsV2 {
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), r.cfg.CommandTimeout)
	defer cancel()
	resp, err := proc.Call(ctx, "negotiate_protocol", map[string]any{"protocolVersion": 2})
	if err != nil {
		return fmt.Errorf("negotiate protocol v2: %w", err)
	}
	if !resp.Success {
		return fmt.Errorf("negotiate protocol v2 failed: %s", responseError(resp))
	}
	return nil
}

func responseError(resp Response) string {
	if resp.Error != "" {
		return resp.Error
	}
	if resp.Code != "" {
		return resp.Code
	}
	return "omp rejected command"
}

func (r *Runner) failStartup(err error) {
	r.mu.Lock()
	if r.rec.Status != "queued" {
		r.mu.Unlock()
		return
	}
	r.rec.Status = "failed"
	r.rec.Error = err.Error()
	r.rec.CurrentActivity = ""
	r.saveLocked()
	r.mu.Unlock()
	r.log("error", "worker startup failed: "+err.Error())
}

func (r *Runner) newGenerationLocked(brief string) *generation {
	r.genSeq++
	g := &generation{
		rpcID:  fmt.Sprintf("%s-g%d", shortID(r.rec.ID), r.genSeq),
		brief:  brief,
		active: true,
		done:   make(chan struct{}),
	}
	r.currentGen = g
	return g
}

func shortID(id string) string {
	if len(id) >= 8 {
		return id[:8]
	}
	return id
}

func (r *Runner) sendInitialPrompt(proc *ompProc) {
	r.opMu.Lock()
	defer r.opMu.Unlock()
	r.mu.Lock()
	if r.cancelStart || r.shuttingDown || r.rec.Status != "queued" || r.proc != proc {
		r.mu.Unlock()
		return
	}
	g := r.newGenerationLocked(r.rec.Brief)
	r.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), r.cfg.CommandTimeout)
	resp, err := proc.CallWithID(ctx, g.rpcID, "prompt", map[string]any{"message": g.brief})
	cancel()

	r.mu.Lock()
	if r.currentGen != g || !g.active {
		r.mu.Unlock()
		return
	}
	if err != nil {
		g.active = false
		g.closeDone()
		r.currentGen = nil
		r.rec.Status = "failed"
		r.rec.Error = "send prompt: " + err.Error()
		r.rec.CurrentActivity = ""
		r.saveLocked()
		r.mu.Unlock()
		r.log("error", "prompt send failed: "+err.Error())
		return
	}
	if !resp.Success {
		g.active = false
		g.closeDone()
		r.currentGen = nil
		r.rec.Status = "failed"
		r.rec.Error = "omp rejected prompt: " + responseError(resp)
		r.rec.CurrentActivity = ""
		r.saveLocked()
		r.mu.Unlock()
		r.log("error", "prompt rejected: "+responseError(resp))
		return
	}
	r.rec.Status = "running"
	r.rec.CurrentActivity = "Thinking"
	r.rec.Error = ""
	r.saveLocked()
	r.mu.Unlock()
	r.log("info", "worker running")
}

func (r *Runner) handleExit(proc *ompProc, err error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.proc != proc {
		return
	}
	r.proc = nil
	if r.shuttingDown {
		return
	}
	switch r.rec.Status {
	case "running":
		g := r.currentGen
		aborting := g != nil && g.abortRequested
		if g != nil {
			g.active = false
			g.closeDone()
		}
		r.currentGen = nil
		r.pendingSteer = nil
		if aborting {
			r.rec.Status = "cancelled"
			r.rec.Result = ""
			r.rec.Error = ""
			r.rec.CurrentActivity = ""
			r.saveLocked()
			r.log("info", "worker cancelled")
		} else {
			r.rec.Status = "dead"
			if err == nil {
				err = errors.New("omp exited unexpectedly")
			}
			r.rec.Error = "omp worker exited unexpectedly: " + err.Error()
			r.rec.CurrentActivity = ""
			r.saveLocked()
			r.log("error", r.rec.Error)
		}
	case "queued", "idle":
		// Startup failures are finalized by startInitial; idle processes are parked.
	}
}
