package agent

import (
	"context"
	"errors"
	"sync"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/redact"
	"collab/node/internal/store"
)

type workerRuntime struct {
	sup *Supervisor

	id     string
	ctx    context.Context
	cancel context.CancelFunc
	done   chan struct{}
	once   sync.Once

	mu           sync.Mutex
	rec          model.WorkerRecord
	aborting     bool
	shuttingDown bool
	finalized    bool
	steerNotify  chan struct{}
}

func newWorkerRuntime(sup *Supervisor, rec model.WorkerRecord) *workerRuntime {
	model.NormalizeWorker(&rec.Worker)
	ctx, cancel := context.WithCancel(context.Background())
	return &workerRuntime{
		sup:         sup,
		id:          rec.ID,
		ctx:         ctx,
		cancel:      cancel,
		done:        make(chan struct{}),
		rec:         rec,
		steerNotify: make(chan struct{}, 1),
	}
}

func (a *workerRuntime) closeDone() {
	a.once.Do(func() { close(a.done) })
}

func (a *workerRuntime) snapshotLocked() model.Worker {
	w := a.rec.Worker
	w.ChangedPaths = append([]string(nil), a.rec.ChangedPaths...)
	w.TestEvidence = append([]string(nil), a.rec.TestEvidence...)
	model.NormalizeWorker(&w)
	return w
}

func (a *workerRuntime) log(level, message string) {
	a.sup.logf(level, "worker", a.id+": "+message)
}

func (a *workerRuntime) isStopping() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.aborting || a.shuttingDown || a.finalized
}

func (a *workerRuntime) testCrash(stage string) bool {
	if a.sup.testCrash == nil {
		return false
	}
	return a.sup.testCrash(stage)
}

func (a *workerRuntime) setActivity(activity string) (bool, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return false, nil
	}
	if a.rec.CurrentActivity == activity {
		return false, nil
	}
	a.rec.CurrentActivity = activity
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return false, err
	}
	return true, nil
}

// steer atomically records acceptance only while this Worker is running.
func (a *workerRuntime) steer(ctx context.Context, requestID, message string) (model.Worker, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return model.Worker{}, ErrNotRunning
	}
	if ctx != nil && ctx.Err() != nil {
		return model.Worker{}, ctx.Err()
	}
	if _, err := a.sup.st.AcceptWorkerSteer(requestID, a.id, message); err != nil {
		if errors.Is(err, store.ErrNotRunning) || errors.Is(err, store.ErrNotFound) {
			return model.Worker{}, ErrNotRunning
		}
		return model.Worker{}, err
	}
	if a.rec.Executor == "omp" {
		a.notifySteer()
	}
	return a.snapshotLocked(), nil
}

func (a *workerRuntime) steerIdempotent(ctx context.Context, requestID, message string) (model.Worker, []byte, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return model.Worker{}, nil, ErrNotRunning
	}
	if ctx != nil && ctx.Err() != nil {
		return model.Worker{}, nil, ctx.Err()
	}
	worker, response, err := a.sup.st.AcceptWorkerSteerIdempotent(requestID, a.id, message)
	if err != nil {
		if errors.Is(err, store.ErrNotRunning) || errors.Is(err, store.ErrNotFound) {
			return model.Worker{}, nil, ErrNotRunning
		}
		return model.Worker{}, nil, err
	}
	if a.rec.Executor == "omp" {
		a.notifySteer()
	}
	return worker, response, nil
}

func (a *workerRuntime) abort(ctx context.Context) (model.Worker, error) {
	a.mu.Lock()
	if a.finalized {
		snap := a.snapshotLocked()
		a.mu.Unlock()
		return snap, nil
	}
	if a.rec.Status == "queued" {
		worker, applied, err := a.sup.st.CancelQueuedWorker(a.id)
		if err != nil {
			a.mu.Unlock()
			return model.Worker{}, err
		}
		a.rec.Worker = worker
		if applied {
			a.finalized = true
			a.cancel()
			a.closeDone()
			a.mu.Unlock()
			a.log("info", "worker cancelled")
			return worker, nil
		}
		if worker.Status != "running" {
			a.finalized = true
			a.closeDone()
			a.mu.Unlock()
			return worker, nil
		}
		a.rec.Status = "running"
	}
	if a.rec.Status != "running" {
		snap := a.snapshotLocked()
		a.mu.Unlock()
		return snap, nil
	}
	a.aborting = true
	a.cancel()
	a.mu.Unlock()
	grace := a.sup.settings().Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	wait := grace*2 + 5*time.Second
	if ctx != nil {
		if deadline, ok := ctx.Deadline(); ok {
			if remaining := time.Until(deadline); remaining > 0 && remaining < wait {
				wait = remaining
			}
		}
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-a.done:
	case <-timer.C:
		a.mu.Lock()
		if !a.finalized {
			a.rec.Status = "cancelled"
			a.rec.CurrentActivity = ""
			a.rec.Result = ""
			a.rec.Error = ""
			if a.rec.StartedAt != "" {
				a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
			}
			if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
				a.log("error", "force persist abort failed")
			}
			a.finalized = true
			a.closeDone()
		}
		a.mu.Unlock()
	}
	a.mu.Lock()
	snap := a.snapshotLocked()
	a.mu.Unlock()
	return snap, nil
}

// shutdown preserves durable resumable state. It cancels in-flight provider or
// tool work, leaves queued Workers queued, and leaves running Workers running
// for startup recovery; it does not blanket-mark active Workers interrupted.
func (a *workerRuntime) shutdown() {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	a.shuttingDown = true
	a.cancel()
	a.mu.Unlock()
	grace := a.sup.settings().Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	timer := time.NewTimer(grace*2 + 5*time.Second)
	defer timer.Stop()
	select {
	case <-a.done:
	case <-timer.C:
		a.mu.Lock()
		if !a.finalized {
			a.finalized = true
			a.closeDone()
			a.log("warn", "shutdown timed out; durable state preserved for restart")
		}
		a.mu.Unlock()
	}
}

func (a *workerRuntime) handleStopped() {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	if a.aborting {
		a.rec.Status = "cancelled"
		a.rec.CurrentActivity = ""
		a.rec.Result = ""
		a.rec.Error = ""
		if a.rec.StartedAt != "" {
			a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
		}
		if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
			a.log("error", "persist abort failed")
		}
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
		a.log("info", "worker cancelled")
		return
	}
	if a.shuttingDown {
		a.finalized = true
		a.cancel()
		a.mu.Unlock()
		a.log("info", "worker preserved for restart")
		return
	}
	a.finalized = true
	a.mu.Unlock()
}

func (a *workerRuntime) finishInterrupted(reason string) {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	if a.aborting || a.shuttingDown {
		a.mu.Unlock()
		a.handleStopped()
		return
	}
	message := redact.Bounded(reason, 1000)
	a.rec.Status = "interrupted"
	a.rec.CurrentActivity = ""
	a.rec.Result = ""
	a.rec.Error = message
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist interruption failed")
	}
	a.finalized = true
	a.closeDone()
	a.mu.Unlock()
	a.log("warn", "worker interrupted")
}

func (a *workerRuntime) finishFailed(err error) {
	a.mu.Lock()
	if a.finalized {
		a.mu.Unlock()
		return
	}
	if a.aborting || a.shuttingDown {
		a.mu.Unlock()
		a.handleStopped()
		return
	}
	message := redact.Bounded(err.Error(), 1000)
	a.rec.Status = "failed"
	a.rec.Result = ""
	a.rec.CurrentActivity = ""
	if a.rec.StartedAt != "" {
		a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	a.rec.Error = message
	if uerr := a.sup.st.UpdateWorker(&a.rec); uerr != nil {
		a.log("error", "persist failure failed")
	}
	a.finalized = true
	a.closeDone()
	a.mu.Unlock()
	a.log("error", "worker failed")
}
