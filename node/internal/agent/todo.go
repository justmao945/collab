package agent

import (
	"collab/node/internal/model"
	"collab/node/internal/tools"
)

// handleToolEvent records per-tool latency, bounded tool counts, and todo
// state, persisting them on the Worker record. It is invoked by the tool
// registry once per call, including failed calls (latency/count only).
func (a *workerRuntime) handleToolEvent(ev tools.Event) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return
	}
	changed := false
	if ev.LatencyMs >= 0 {
		a.rec.UsageState.RecordToolLatency(ev.LatencyMs)
		changed = true
	}
	if ev.Tool != "" {
		a.rec.ToolStats = model.RecordToolStat(a.rec.ToolStats, ev.Tool)
		changed = true
	}
	if ev.TodosWrite {
		a.rec.Todos = append([]model.WorkerTodo{}, ev.Todos...)
		changed = true
	}
	if !changed {
		return
	}
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist tool stats failed: "+err.Error())
	}
}

// recordRoundStats persists retry counts, image-drop state, and the bounded
// failure class for a provider round. A success clears any previous class; a
// final failure records its class. Best-effort: stats must not fail the Worker.
func (a *workerRuntime) recordRoundStats(retriesDelta int, failureClass string, clearFailure, imagesDropped bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return
	}
	changed := false
	if retriesDelta > 0 {
		a.rec.UsageState.Retries += retriesDelta
		changed = true
	}
	if clearFailure && a.rec.UsageState.FailureClass != "" {
		a.rec.UsageState.FailureClass = ""
		changed = true
	}
	if failureClass != "" {
		a.rec.UsageState.FailureClass = failureClass
		changed = true
	}
	if imagesDropped && !a.rec.UsageState.ImagesDropped {
		a.rec.UsageState.ImagesDropped = true
		changed = true
	}
	if !changed {
		return
	}
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		a.log("error", "persist round stats failed: "+err.Error())
	}
}

func (a *workerRuntime) imagesDisabled() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.rec.UsageState.ImagesDropped
}

func (a *workerRuntime) snapshotDigestState(mc *modelContext) {
	a.mu.Lock()
	defer a.mu.Unlock()
	mc.ChangedPaths = append([]string(nil), a.rec.ChangedPaths...)
	mc.Todos = append([]model.WorkerTodo(nil), a.rec.Todos...)
}
