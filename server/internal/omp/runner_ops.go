package omp

import (
	"context"
	"fmt"
	"time"

	"collab/server/internal/model"
)

func (r *Runner) snapshotLocked() model.Worker {
	rec := r.rec
	model.NormalizeWorker(&rec.Worker)
	rec.ChangedPaths = append([]string(nil), rec.ChangedPaths...)
	rec.TestEvidence = append([]string(nil), rec.TestEvidence...)
	return rec.Worker
}

func (r *Runner) removeSteerLocked(target *pendingSteer) {
	for i, ps := range r.pendingSteer {
		if ps == target {
			r.pendingSteer = append(r.pendingSteer[:i], r.pendingSteer[i+1:]...)
			return
		}
	}
}

// Steer sends a native omp steer command to a running worker. A successful
// return means omp accepted/queued the message; application is reported
// separately via OnSteerApplied when the steering user message event appears.
func (r *Runner) Steer(ctx context.Context, requestID, message string) (model.Worker, error) {
	r.opMu.Lock()
	defer r.opMu.Unlock()

	r.mu.Lock()
	if r.rec.Status != "running" || r.currentGen == nil || !r.currentGen.active || r.proc == nil {
		r.mu.Unlock()
		return model.Worker{}, ErrNotRunning
	}
	proc := r.proc
	ps := &pendingSteer{requestID: requestID, message: message}
	r.pendingSteer = append(r.pendingSteer, ps)
	r.mu.Unlock()

	cctx, cancel := context.WithTimeout(context.Background(), r.cfg.CommandTimeout)
	resp, err := proc.Call(cctx, "steer", map[string]any{"message": message})
	cancel()

	r.mu.Lock()
	if err != nil || !resp.Success {
		r.removeSteerLocked(ps)
		r.mu.Unlock()
		if err != nil {
			return model.Worker{}, fmt.Errorf("%w: %v", ErrRPC, err)
		}
		return model.Worker{}, fmt.Errorf("%w: %s", ErrRPC, responseError(resp))
	}
	ps.accepted = true
	applied := ps.applied
	if applied {
		r.removeSteerLocked(ps)
	}
	if r.cfg.OnSteerAccepted != nil {
		r.cfg.OnSteerAccepted(r.rec.ID, requestID, message)
	}
	if applied && r.cfg.OnSteerApplied != nil {
		r.cfg.OnSteerApplied(r.rec.ID, requestID)
	}
	snap := r.snapshotLocked()
	r.mu.Unlock()
	return snap, nil
}

// Abort stops the current run (or cancels a queued worker). Aborting a worker
// that is already stopped is a no-op returning its current snapshot.
func (r *Runner) Abort(ctx context.Context) (model.Worker, error) {
	r.opMu.Lock()
	defer r.opMu.Unlock()

	r.mu.Lock()
	switch r.rec.Status {
	case "idle", "failed", "interrupted", "cancelled", "dead":
		snap := r.snapshotLocked()
		r.mu.Unlock()
		return snap, nil
	case "queued":
		r.cancelStart = true
		if r.currentGen != nil {
			r.currentGen.active = false
			r.currentGen.closeDone()
			r.currentGen = nil
		}
		r.pendingSteer = nil
		r.rec.Status = "cancelled"
		r.rec.CurrentActivity = ""
		r.rec.Result = ""
		r.rec.Error = ""
		r.saveLocked()
		proc := r.proc
		r.proc = nil
		snap := r.snapshotLocked()
		r.mu.Unlock()
		if proc != nil {
			proc.StopGracefully(r.cfg.AbortGrace)
		}
		return snap, nil
	case "running":
		g := r.currentGen
		if g == nil {
			r.rec.Status = "cancelled"
			r.rec.CurrentActivity = ""
			r.rec.Result = ""
			r.rec.Error = ""
			r.saveLocked()
			snap := r.snapshotLocked()
			r.mu.Unlock()
			return snap, nil
		}
		g.abortRequested = true
		proc := r.proc
		r.mu.Unlock()

		deadline := time.Now().Add(r.cfg.AbortGrace)
		if proc != nil {
			cctx, cancel := context.WithDeadline(context.Background(), deadline)
			_, _ = proc.Call(cctx, "abort", nil)
			cancel()
		}
		remaining := time.Until(deadline)
		if remaining < 0 {
			remaining = 0
		}
		timer := time.NewTimer(remaining)
		select {
		case <-g.done:
			timer.Stop()
		case <-timer.C:
			if proc != nil {
				proc.KillNow()
			}
			r.mu.Lock()
			r.finalizeLocked(g, nil)
			r.mu.Unlock()
		}
		r.mu.Lock()
		procNow := r.proc
		r.proc = nil
		snap := r.snapshotLocked()
		r.mu.Unlock()
		if procNow != nil {
			procNow.StopGracefully(r.cfg.ParkGrace)
		}
		return snap, nil
	default:
		snap := r.snapshotLocked()
		r.mu.Unlock()
		return snap, nil
	}
}

// StopForShutdown interrupts an active worker without replay and stops the
// omp process group.
func (r *Runner) StopForShutdown() {
	r.opMu.Lock()
	defer r.opMu.Unlock()
	r.mu.Lock()
	r.shuttingDown = true
	if r.rec.Status == "queued" || r.rec.Status == "running" {
		if r.currentGen != nil {
			r.currentGen.active = false
			r.currentGen.closeDone()
		}
		r.currentGen = nil
		r.pendingSteer = nil
		r.rec.Status = "interrupted"
		r.rec.Error = "server shutting down"
		r.rec.CurrentActivity = ""
		r.saveLocked()
	}
	proc := r.proc
	r.proc = nil
	r.mu.Unlock()
	if proc != nil {
		proc.StopGracefully(r.cfg.ParkGrace)
	}
}

// WaitingForSteerApplied is used by tests and callers that need the pending
// list length.
func (r *Runner) PendingSteers() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.pendingSteer)
}
