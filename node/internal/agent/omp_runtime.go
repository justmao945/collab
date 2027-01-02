package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
	"sync"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/omprpc"
	"collab/node/internal/redact"
)

const (
	ompReadyTimeout       = 60 * time.Second
	ompNegotiateTimeout   = 30 * time.Second
	maxOmpDiagnosticChars = 200
)

var errOmpDone = errors.New("omp session done")

type ompPendingBash struct {
	command string
	entry   string
}

type ompSession struct {
	a      *workerRuntime
	proc   *ompProcess
	client *omprpc.Client
	cwd    string
	ready  bool

	frames     <-chan ompFrameMsg
	readCancel context.CancelFunc
	closeOnce  sync.Once

	promptSeq      int
	runActive      bool
	activePromptID string
	pendingBash    map[string]ompPendingBash
	done           bool
}

func (a *workerRuntime) notifySteer() {
	select {
	case a.steerNotify <- struct{}{}:
	default:
	}
}

func (a *workerRuntime) updateOmpRunning(mutate func(rec *model.WorkerRecord)) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return errStopped
	}
	candidate := a.rec
	mutate(&candidate)
	model.NormalizeWorker(&candidate.Worker)
	candidate.SyncUsage()
	if err := a.sup.st.UpdateWorker(&candidate); err != nil {
		return err
	}
	a.rec = candidate
	return nil
}

func (a *workerRuntime) ompSetActivity(activity string) error {
	if _, err := a.setActivity(activity); err != nil {
		return err
	}
	return nil
}

func (a *workerRuntime) finalizeOmpIdle(result string) error {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return nil
	}
	if a.aborting || a.shuttingDown || a.rec.Status != "running" {
		a.mu.Unlock()
		return errStopped
	}
	a.rec.Status = "idle"
	a.rec.CurrentActivity = ""
	if strings.TrimSpace(result) == "" {
		result = fallbackReport(a.rec)
	}
	a.rec.Result = strings.TrimRight(truncateResult(result), "\n")
	a.rec.Error = ""
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	model.NormalizeWorker(&a.rec.Worker)
	a.rec.SyncUsage()
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.mu.Unlock()
		return err
	}
	a.finalized = true
	a.cancel()
	a.closeDone()
	a.mu.Unlock()
	a.log("info", "worker idle")
	return nil
}

func (a *workerRuntime) finishOmpCancelled() {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	a.rec.Status = "cancelled"
	a.rec.CurrentActivity = ""
	a.rec.Result = ""
	a.rec.Error = ""
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist omp cancellation failed")
	}
	a.finalized = true
	a.cancel()
	a.closeDone()
	a.mu.Unlock()
	a.log("info", "worker cancelled")
}

func (a *workerRuntime) finishOmpInterrupted(reason string) {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	if a.rec.Status == "queued" {
		a.finalized = true
		a.cancel()
		a.closeDone()
		a.mu.Unlock()
		a.log("info", "worker preserved for restart")
		return
	}
	a.rec.Status = "interrupted"
	a.rec.CurrentActivity = ""
	a.rec.Result = ""
	a.rec.Error = redact.Bounded(reason, 1000)
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist omp interruption failed")
	}
	a.finalized = true
	a.cancel()
	a.closeDone()
	a.mu.Unlock()
	a.log("warning", "worker interrupted")
}

func (a *workerRuntime) handleOmpStopped() {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	aborting := a.aborting
	shutting := a.shuttingDown
	a.mu.Unlock()
	switch {
	case aborting:
		a.finishOmpCancelled()
	case shutting:
		a.finishOmpInterrupted(model.OmpShutdownInterruptedReason)
	default:
		a.mu.Lock()
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
	}
}

func ompCommandError(resp omprpc.Response) string {
	msg := strings.TrimSpace(resp.ErrorText())
	if msg == "" {
		return "command failed"
	}
	return redact.Bounded(msg, 500)
}

func ompAgentInvoked(resp omprpc.Response) bool {
	var data struct {
		AgentInvoked *bool `json:"agentInvoked"`
	}
	if len(resp.Data) == 0 {
		return true
	}
	if err := json.Unmarshal(resp.Data, &data); err != nil || data.AgentInvoked == nil {
		return true
	}
	return *data.AgentInvoked
}

func ompExitedError(proc *ompProcess) error {
	if proc == nil {
		return errors.New("omp exited before completion")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	res, err := proc.wait(ctx)
	if err == nil {
		return fmt.Errorf("omp exited (code %d)", res.code)
	}
	return errors.New("omp exited before completion")
}

func ompPromptFailure(resp omprpc.Response) error {
	return fmt.Errorf("omp prompt failed: %s", ompCommandError(resp))
}

func (a *workerRuntime) runOmp() error {
	a.mu.Lock()
	rec := a.rec
	stopping := a.finalized || a.aborting || a.shuttingDown || rec.Status != "queued"
	a.mu.Unlock()
	if stopping {
		if a.ctx.Err() != nil || a.isStopping() {
			return errStopped
		}
		return nil
	}
	settings := a.sup.settings()
	cfg := settings.Omp
	binary, err := config.ResolveOmpBinary(cfg)
	if err != nil {
		return fmt.Errorf("omp binary is unavailable: %w", err)
	}
	dir, err := ompSessionDir(a.sup.st.CanonicalDataDir())
	if err != nil {
		return err
	}
	args, err := buildOmpLaunchArgs(rec, dir, rec.ProfilePrompt)
	if err != nil {
		return err
	}
	initial := initialWorkerMessages(rec.ProfilePrompt, rec.Brief, "")
	a.mu.Lock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "queued" {
		a.mu.Unlock()
		return errStopped
	}
	a.rec.CurrentActivity = "Thinking"
	a.rec.Error = ""
	started, err := a.sup.st.StartWorker(&a.rec, initial)
	if err != nil {
		a.mu.Unlock()
		return fmt.Errorf("persist Worker start: %w", err)
	}
	if !started {
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
		return nil
	}
	root := a.rec.ProjectRoot
	a.mu.Unlock()

	grace := settings.Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	artifactsDir := a.prepareArtifactsDir()
	proc, err := startOmpProcess(binary, args, grace, artifactsDir)
	if err != nil {
		return err
	}
	s := &ompSession{a: a, proc: proc, cwd: root, pendingBash: map[string]ompPendingBash{}}
	s.client = omprpc.New(proc.stdin, proc.stdout)
	defer s.close()

	readyCtx, cancel := context.WithTimeout(a.ctx, ompReadyTimeout)
	_, err = s.client.WaitReady(readyCtx)
	cancel()
	if err != nil {
		if a.ctx.Err() != nil || a.isStopping() {
			return errStopped
		}
		if errors.Is(err, context.DeadlineExceeded) {
			return errors.New("omp did not become ready within 60s")
		}
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return ompExitedError(proc)
		}
		return err
	}
	negCtx, cancel := context.WithTimeout(a.ctx, ompNegotiateTimeout)
	err = s.client.Negotiate(negCtx)
	cancel()
	if err != nil {
		if a.ctx.Err() != nil || a.isStopping() {
			return errStopped
		}
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return ompExitedError(proc)
		}
		return err
	}
	s.ready = true
	s.startFrames()

	promptID := s.nextPromptID()
	resp, err := s.client.RequestWithID(a.ctx, promptID, "prompt", map[string]any{"message": rec.Brief})
	if err != nil {
		if a.ctx.Err() != nil || a.isStopping() {
			return errStopped
		}
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return ompExitedError(proc)
		}
		return fmt.Errorf("omp prompt: %w", err)
	}
	if !resp.Success {
		return ompPromptFailure(resp)
	}
	if !ompAgentInvoked(resp) {
		done, err := s.completePrompt()
		if err != nil {
			return err
		}
		if done {
			return nil
		}
		return s.loop()
	}
	s.runActive = true
	s.activePromptID = promptID
	if err := s.applyPendingSteers(a.ctx); err != nil {
		if a.ctx.Err() != nil || a.isStopping() {
			return s.handleStop()
		}
		return err
	}
	return s.loop()
}
