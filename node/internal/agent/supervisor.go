// Package agent implements the native Worker runtime and the omp subprocess
// Worker runtime. A Supervisor owns one goroutine per active Worker; each
// Worker runs its executor loop and persists public state through per-task
// JSONL files.
package agent

import (
	"context"
	"errors"
	"sync"

	"collab/node/internal/config"
	"collab/node/internal/mcp"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

// ErrNotRunning means the Worker is not currently accepting steer commands.
var ErrNotRunning = errors.New("worker is not running")

// Supervisor owns all Worker runtimes for one node process.
type Supervisor struct {
	st       *store.Store
	streamer provider.Streamer
	settings func() config.Settings
	logf     func(level, source, message string)

	mu       sync.Mutex
	workers  map[string]*workerRuntime
	shutting bool
	mcpMgr   *mcp.Manager

	// beforeStartHook is a test-only barrier invoked at the top of the Worker
	// goroutine before the queued->running transition.
	beforeStartHook func()
	// testCrash is a test-only fault injector. Returning true at a checkpoint
	// returns errSimulatedCrash without writing the next durable transition.
	testCrash func(stage string) bool
	// testCommitResultError is a test-only fault injector for a tool-result
	// commit failure after the tool has already executed.
	testCommitResultError func() error
	// testToolHook is a test-only observer invoked around each actual tool run
	// with phase "start" and "done". It must remain bounded and concurrency-safe.
	testToolHook func(ctx context.Context, phase, callID, toolName string)
	// testRegistryHook is a test-only seam applied to each Worker's tool registry.
	testRegistryHook func(*tools.Registry)
}

// SetMCPManager installs the shared MCP manager before Workers start.
func (s *Supervisor) SetMCPManager(m *mcp.Manager) {
	s.mu.Lock()
	s.mcpMgr = m
	s.mu.Unlock()
}

func (s *Supervisor) getMCPManager() *mcp.Manager {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.mcpMgr
}

// NewSupervisor constructs the native runtime supervisor.
func NewSupervisor(st *store.Store, streamer provider.Streamer, settings func() config.Settings, logf func(level, source, message string)) *Supervisor {
	if logf == nil {
		logf = func(string, string, string) {}
	}
	if settings == nil {
		settings = func() config.Settings { return config.Settings{Limits: config.DefaultLimits()} }
	}
	return &Supervisor{
		st:       st,
		streamer: streamer,
		settings: settings,
		logf:     logf,
		workers:  map[string]*workerRuntime{},
	}
}

// Start launches a newly created queued Worker asynchronously. Repeated calls
// for the same Worker are ignored.
func (s *Supervisor) Start(workerID string) {
	// Registration and the queued check are one critical section with Abort:
	// an immediate abort either sees this runtime or cancels the queued row
	// before Start can register it.
	s.mu.Lock()
	if s.shutting {
		s.mu.Unlock()
		return
	}
	if _, ok := s.workers[workerID]; ok {
		s.mu.Unlock()
		return
	}
	rec, err := s.st.GetWorker(workerID)
	if err != nil {
		s.mu.Unlock()
		s.logf("error", "worker", "load worker for start: "+err.Error())
		return
	}
	if rec.Status != "queued" {
		s.mu.Unlock()
		return
	}
	run := newWorkerRuntime(s, rec)
	s.workers[workerID] = run
	s.mu.Unlock()
	s.launch(run)
}

func (s *Supervisor) launch(run *workerRuntime) {
	go func() {
		run.run()
		s.mu.Lock()
		if s.workers[run.id] == run {
			delete(s.workers, run.id)
		}
		s.mu.Unlock()
	}()
}

// Recover registers all durable queued/running Workers and launches them. It
// must be called after PlanWorkerRecovery and before the LAN listener accepts
// requests, so queued aborts and recovered running aborts see a live runtime.
func (s *Supervisor) Recover() error {
	s.mu.Lock()
	if s.shutting {
		s.mu.Unlock()
		return nil
	}
	recs, err := s.st.ListRecoverableWorkers()
	if err != nil {
		s.mu.Unlock()
		return err
	}
	launched := make([]*workerRuntime, 0, len(recs))
	for _, rec := range recs {
		if rec.Status != "queued" && rec.Status != "running" {
			continue
		}
		if rec.Executor == "omp" && rec.Status == "running" {
			continue
		}
		if _, ok := s.workers[rec.ID]; ok {
			continue
		}
		run := newWorkerRuntime(s, rec)
		s.workers[rec.ID] = run
		launched = append(launched, run)
	}
	s.mu.Unlock()
	for _, run := range launched {
		s.launch(run)
	}
	return nil
}

// Steer accepts a native steer while the Worker is running (Node Config path, no
// HTTP idempotency record). Acceptance is durable but application occurs only
// at a safe model boundary.
func (s *Supervisor) Steer(ctx context.Context, workerID, requestID, message string) (model.Worker, error) {
	s.mu.Lock()
	run := s.workers[workerID]
	s.mu.Unlock()
	if run == nil {
		return model.Worker{}, ErrNotRunning
	}
	return run.steer(ctx, requestID, message)
}

// SteerIdempotent accepts a device steer and atomically persists its accepted
// event, HTTP 200 response, and idempotency completion.
func (s *Supervisor) SteerIdempotent(ctx context.Context, workerID, requestID, message string) (model.Worker, []byte, error) {
	s.mu.Lock()
	run := s.workers[workerID]
	s.mu.Unlock()
	if run == nil {
		return model.Worker{}, nil, ErrNotRunning
	}
	return run.steerIdempotent(ctx, requestID, message)
}

// Abort stops active HTTP/tool work for a Worker. Terminal Workers return
// their current snapshot unchanged.
func (s *Supervisor) Abort(ctx context.Context, workerID string) (model.Worker, error) {
	s.mu.Lock()
	run := s.workers[workerID]
	if run == nil {
		// Keep the supervisor lock across the no-runtime fallback so Start
		// cannot register a runtime between this check and the conditional
		// queued cancellation.
		worker, applied, err := s.st.CancelQueuedWorker(workerID)
		s.mu.Unlock()
		if err != nil {
			return model.Worker{}, err
		}
		if applied {
			return worker, nil
		}
		switch worker.Status {
		case "running":
			return model.Worker{}, ErrNotRunning
		default:
			return worker, nil
		}
	}
	s.mu.Unlock()
	return run.abort(ctx)
}

// Shutdown cancels every active Worker's provider/tool contexts and waits
// boundedly for runtimes to stop. Durable resumable state is preserved:
// queued Workers stay queued and running Workers stay running for recovery.
func (s *Supervisor) Shutdown() {
	s.mu.Lock()
	s.shutting = true
	active := make([]*workerRuntime, 0, len(s.workers))
	for _, run := range s.workers {
		active = append(active, run)
	}
	s.mu.Unlock()
	var wg sync.WaitGroup
	for _, run := range active {
		wg.Add(1)
		go func(run *workerRuntime) {
			defer wg.Done()
			run.shutdown()
		}(run)
	}
	wg.Wait()
}
