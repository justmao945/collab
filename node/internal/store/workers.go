package store

import (
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

const maxUnknownDiagnostics = 32

func (s *Store) prepareNewWorkerLocked(rec *model.WorkerRecord) error {
	if rec == nil || !safeIDPattern.MatchString(rec.ID) {
		return errors.New("invalid worker id")
	}
	if !validWorkerStatus(rec.Status) {
		return errors.New("invalid worker status")
	}
	if !model.ValidWorkerTitle(rec.Title) {
		return errors.New("invalid worker title")
	}
	now := nowUTC()
	if rec.CreatedAt == "" {
		rec.CreatedAt = now
	}
	if rec.UpdatedAt == "" {
		rec.UpdatedAt = rec.CreatedAt
	}
	if p, err := s.GetProject(rec.ProjectID); err == nil {
		if rec.ProjectRoot == "" {
			rec.ProjectRoot = p.Root
		}
		if rec.ProjectName == "" {
			rec.ProjectName = p.Name()
		}
	} else if rec.ProjectName == "" {
		rec.ProjectName = rec.ProjectID
	}
	if rec.ProfileName == "" {
		if a, ok := config.FindAgent(config.ResolveAgents(s.cfg.Agents, s.cfg.Omp), rec.ProfileID); ok {
			rec.ProfileName = a.Name
		} else {
			rec.ProfileName = rec.ProfileID
		}
	}
	model.NormalizeWorker(&rec.Worker)
	return nil
}

// CreateWorker creates one queued/initial task file without idempotency. It is
// used by runtime setup and tests; HTTP creation uses CreateWorkerIdempotent.
func (s *Store) CreateWorker(rec *model.WorkerRecord) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed != nil {
		return s.failed
	}
	if _, exists := s.tasks[rec.ID]; exists {
		return ErrAlreadyExists
	}
	candidate := copyWorkerRecord(*rec)
	if err := s.prepareNewWorkerLocked(&candidate); err != nil {
		return err
	}
	if candidate.Status == "queued" || candidate.Status == "running" {
		if err := validateLoadedWorkerAgainstConfig(&taskState{rec: candidate}, s.cfg, s.dataDir); err != nil {
			return err
		}
	}
	st := &taskState{rec: candidate, path: filepath.Join(s.dataDir, tasksDirName, candidate.ID+".jsonl")}
	if err := s.createTaskFileLocked(st); err != nil {
		s.failed = err
		return err
	}
	s.tasks[candidate.ID] = st
	*rec = copyWorkerRecord(candidate)
	return nil
}

// CreateWorkerIdempotent creates a new task file whose leading snapshot
// atomically contains the Worker and its completed creation response.
func (s *Store) CreateWorkerIdempotent(rec *model.WorkerRecord, requestID string, status int, response []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed != nil {
		return s.failed
	}
	pending, ok := s.pending[requestID]
	if !ok {
		if _, exists := s.idem[requestID]; exists {
			return ErrRequestConflict
		}
		return fmt.Errorf("no pending idempotency reservation for %q", requestID)
	}
	if pending.rec.Action != "worker.create" {
		return ErrRequestConflict
	}
	if _, exists := s.tasks[rec.ID]; exists {
		return ErrAlreadyExists
	}
	candidate := copyWorkerRecord(*rec)
	if err := s.prepareNewWorkerLocked(&candidate); err != nil {
		return err
	}
	if candidate.Status == "queued" || candidate.Status == "running" {
		if err := validateLoadedWorkerAgainstConfig(&taskState{rec: candidate}, s.cfg, s.dataDir); err != nil {
			return err
		}
	}
	ts := nowUTC()
	idem := taskIdempotency{
		RequestID: requestID, Action: pending.rec.Action, RequestHash: pending.rec.RequestHash,
		StatusCode: status, Response: string(response), CreatedAt: ts,
	}
	if err := validateTaskIdempotency([]taskIdempotency{idem}); err != nil {
		return err
	}
	st := &taskState{
		rec: candidate, idempotency: []taskIdempotency{idem},
		path: filepath.Join(s.dataDir, tasksDirName, candidate.ID+".jsonl"),
	}
	if err := s.createTaskFileLocked(st); err != nil {
		s.failed = err
		return err
	}
	s.tasks[candidate.ID] = st
	delete(s.pending, requestID)
	s.idem[requestID] = idemEntry{rec: taskIdemToModel(idem), workerID: candidate.ID}
	*rec = copyWorkerRecord(candidate)
	return nil
}

// UpdateWorker persists the full internal WorkerRecord. Terminal transitions
// atomically remove messages/completed ledger and compact the task file.
func (s *Store) UpdateWorker(rec *model.WorkerRecord) error {
	if rec == nil {
		return errors.New("nil worker")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[rec.ID]
	if st == nil {
		return ErrNotFound
	}
	candidate := copyWorkerRecord(*rec)
	if !validWorkerStatus(candidate.Status) {
		return errors.New("invalid worker status")
	}
	candidate.UpdatedAt = nowUTC()
	model.NormalizeWorker(&candidate.Worker)
	candidate.SyncUsage()
	ops := []taskOp{{Op: "worker.put", Worker: &candidate}}
	compact := false
	if isTerminalStatus(candidate.Status) {
		diags := terminalDiagnostics(st, candidate.Status)
		ops = append(ops,
			taskOp{Op: "diagnostics.put", Diagnostics: &diags},
			taskOp{Op: "context.delete"},
		)
		compact = true
	}
	if err := s.commitTaskOpsLocked(st, ops, compact); err != nil {
		return err
	}
	*rec = copyWorkerRecord(st.rec)
	return nil
}

func terminalDiagnostics(st *taskState, status string) []model.WorkerToolCall {
	out := append([]model.WorkerToolCall{}, st.diagnostics...)
	if st.context != nil && status == "interrupted" {
		for _, row := range st.context.ToolCalls {
			if row.State == model.ToolCallUnknown || (row.State == model.ToolCallRunning && !model.IsReplayableTool(row.ToolName)) {
				row.State = model.ToolCallUnknown
				out = appendUniqueDiag(out, row)
			}
		}
	}
	if len(out) > maxUnknownDiagnostics {
		out = out[len(out)-maxUnknownDiagnostics:]
	}
	return out
}

func appendUniqueDiag(list []model.WorkerToolCall, row model.WorkerToolCall) []model.WorkerToolCall {
	for i := range list {
		if list[i].CallID == row.CallID && list[i].ToolName == row.ToolName {
			return list
		}
	}
	return append(list, row)
}

// StartWorker atomically performs the conditional queued->running transition
// and writes the initial system/user context.
func (s *Store) StartWorker(rec *model.WorkerRecord, initial []model.ContextMessage) (bool, error) {
	if err := validateInitialWorkerMessages(initial); err != nil {
		return false, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[rec.ID]
	if st == nil {
		return false, ErrNotFound
	}
	if st.rec.Status != "queued" {
		return false, nil
	}
	candidate := copyWorkerRecord(st.rec)
	if rec.ContextWindow > 0 {
		candidate.ContextWindow = rec.ContextWindow
	}
	if rec.StartedAt != "" {
		candidate.StartedAt = rec.StartedAt
	}
	if rec.CurrentActivity != "" {
		candidate.CurrentActivity = rec.CurrentActivity
	}
	if len(rec.Skills) > 0 {
		candidate.Skills = append([]model.SkillSnapshot{}, rec.Skills...)
	}
	if rec.MCP != nil {
		mcpSnap := *rec.MCP
		candidate.MCP = &mcpSnap
	}
	now := nowUTC()
	started := candidate.StartedAt
	if started == "" {
		started = now
	}
	activity := candidate.CurrentActivity
	if activity == "" {
		activity = "Thinking"
	}
	candidate.Status = "running"
	candidate.CurrentActivity = activity
	if candidate.Executor == "omp" {
		candidate.Turn = 0
	} else {
		candidate.Turn = 1
	}
	candidate.Error = ""
	candidate.UpdatedAt = now
	candidate.StartedAt = started
	model.NormalizeWorker(&candidate.Worker)
	candidate.SyncUsage()
	ctx := &model.WorkerContext{Messages: append([]model.ContextMessage{}, initial...), AwaitingModel: true}
	ops := []taskOp{
		{Op: "worker.put", Worker: &candidate},
		{Op: "context.put", Context: ctx},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return false, err
	}
	*rec = copyWorkerRecord(st.rec)
	return true, nil
}

// CancelQueuedWorker conditionally cancels a queued Worker.
func (s *Store) CancelQueuedWorker(workerID string) (model.Worker, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return model.Worker{}, false, ErrNotFound
	}
	if st.rec.Status != "queued" {
		return copyWorker(st.rec.Worker), false, nil
	}
	candidate := copyWorkerRecord(st.rec)
	candidate.Status = "cancelled"
	candidate.CurrentActivity = ""
	candidate.Result = ""
	candidate.Error = ""
	candidate.UpdatedAt = nowUTC()
	candidate.FinishedAt = candidate.UpdatedAt
	model.NormalizeWorker(&candidate.Worker)
	diags := terminalDiagnostics(st, candidate.Status)
	ops := []taskOp{
		{Op: "worker.put", Worker: &candidate},
		{Op: "diagnostics.put", Diagnostics: &diags},
		{Op: "context.delete"},
	}
	if err := s.commitTaskOpsLocked(st, ops, true); err != nil {
		return model.Worker{}, false, err
	}
	return copyWorker(st.rec.Worker), true, nil
}

// GetWorkerContext loads the internal durable context and tool ledger.
func (s *Store) GetWorkerContext(workerID string) (model.WorkerContext, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil || st.context == nil {
		return model.WorkerContext{}, ErrNotFound
	}
	return *copyContext(st.context), nil
}

// ReplaceWorkerContext replaces messages at a model boundary with no ledger.
func (s *Store) ReplaceWorkerContext(workerID string, messages []model.ContextMessage, lastPromptTokens int) error {
	if err := ValidateWorkerContext(model.WorkerRecord{Worker: model.Worker{ID: workerID, Title: "Context update"}}, model.WorkerContext{
		Messages: messages, AwaitingModel: true,
	}); err != nil {
		return err
	}
	if lastPromptTokens < 0 {
		lastPromptTokens = 0
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return ErrNotFound
	}
	if st.rec.Status != "running" {
		return ErrNotRunning
	}
	if st.context == nil {
		return fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if !st.context.AwaitingModel {
		return fmt.Errorf("%w: context replacement outside model boundary", ErrContextState)
	}
	if len(st.context.ToolCalls) != 0 {
		return fmt.Errorf("%w: active tool ledger blocks context replacement", ErrContextState)
	}
	msgs := append([]model.ContextMessage{}, messages...)
	ops := []taskOp{
		{Op: "context.messages_replace", Messages: &msgs},
		{Op: "context.header", Header: &contextHeader{AwaitingModel: true, LastPromptTokens: lastPromptTokens}},
	}
	if lastPromptTokens > 0 && st.rec.UsageState.Context != lastPromptTokens {
		rec := copyWorkerRecord(st.rec)
		rec.UsageState.Context = lastPromptTokens
		rec.SyncUsage()
		ops = append(ops, taskOp{Op: "worker.put", Worker: &rec})
	}
	return s.commitTaskOpsLocked(st, ops, false)
}

// PlanWorkerRecovery reconciles queued/running Workers per task file before
// any runtime or listener starts. Each recovery transition is durably written
// to its own task journal.
func (s *Store) PlanWorkerRecovery(t time.Time) ([]model.Worker, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed != nil {
		return nil, s.failed
	}
	changed := []model.Worker{}
	ids := s.sortedTaskIDsLocked()
	for _, id := range ids {
		st := s.tasks[id]
		if st.rec.Status != "queued" && st.rec.Status != "running" {
			continue
		}
		if st.rec.Status == "running" && st.rec.Executor == "omp" {
			rec := copyWorkerRecord(st.rec)
			markRecoveryInterrupted(&rec, model.OmpRestartInterruptedReason, t)
			diags := append([]model.WorkerToolCall{}, st.diagnostics...)
			ops := []taskOp{
				{Op: "worker.put", Worker: &rec},
				{Op: "diagnostics.put", Diagnostics: &diags},
				{Op: "context.delete"},
			}
			if err := s.commitTaskOpsLocked(st, ops, true); err != nil {
				return nil, err
			}
			changed = append(changed, copyWorker(st.rec.Worker))
			continue
		}
		if st.rec.Status == "queued" {
			if st.context == nil {
				continue
			}
			rec := copyWorkerRecord(st.rec)
			markRecoveryInterrupted(&rec, model.WorkerContextInconsistentError, t)
			diags := []model.WorkerToolCall{}
			ops := []taskOp{
				{Op: "worker.put", Worker: &rec},
				{Op: "diagnostics.put", Diagnostics: &diags},
				{Op: "context.delete"},
			}
			if err := s.commitTaskOpsLocked(st, ops, true); err != nil {
				return nil, err
			}
			changed = append(changed, copyWorker(st.rec.Worker))
			continue
		}
		reason := ""
		preserveUnknown := false
		var rows []model.WorkerToolCall
		if st.context == nil {
			reason = model.WorkerContextInconsistentError
		} else {
			rows = append([]model.WorkerToolCall{}, st.context.ToolCalls...)
			for i := range rows {
				row := &rows[i]
				if row.State == model.ToolCallUnknown {
					reason = model.UnknownToolError(row.ToolName)
					preserveUnknown = true
					break
				}
				if row.State == model.ToolCallPending && strings.HasPrefix(row.ToolName, "mcp__") {
					reason = model.UnknownToolError(row.ToolName)
					row.State = model.ToolCallUnknown
					row.Error = reason
					preserveUnknown = true
					break
				}
				if row.State == model.ToolCallRunning && !model.IsReplayableTool(row.ToolName) {
					reason = model.UnknownToolError(row.ToolName)
					row.State = model.ToolCallUnknown
					row.Error = reason
					preserveUnknown = true
					break
				}
			}
			if reason == "" {
				if err := ValidateWorkerContext(st.rec, *st.context); err != nil {
					reason = model.WorkerContextInconsistentError
				}
			}
		}
		rec := copyWorkerRecord(st.rec)
		if reason != "" {
			markRecoveryInterrupted(&rec, reason, t)
			diags := append([]model.WorkerToolCall{}, st.diagnostics...)
			if preserveUnknown {
				for _, row := range rows {
					if row.State == model.ToolCallUnknown {
						diags = appendUniqueDiag(diags, row)
					}
				}
			}
			if len(diags) > maxUnknownDiagnostics {
				diags = diags[len(diags)-maxUnknownDiagnostics:]
			}
			ops := []taskOp{
				{Op: "worker.put", Worker: &rec},
				{Op: "diagnostics.put", Diagnostics: &diags},
				{Op: "context.delete"},
			}
			if err := s.commitTaskOpsLocked(st, ops, true); err != nil {
				return nil, err
			}
			changed = append(changed, copyWorker(st.rec.Worker))
			continue
		}
		rec.CurrentActivity = "Resuming"
		rec.UpdatedAt = nowUTCAt(t)
		ops := []taskOp{{Op: "worker.put", Worker: &rec}}
		if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
			return nil, err
		}
		changed = append(changed, copyWorker(st.rec.Worker))
	}
	return changed, nil
}

func markRecoveryInterrupted(rec *model.WorkerRecord, reason string, t time.Time) {
	now := nowUTCAt(t)
	rec.Status = "interrupted"
	rec.Error = reason
	rec.CurrentActivity = ""
	rec.Result = ""
	rec.UpdatedAt = now
	if rec.StartedAt != "" {
		rec.FinishedAt = now
	}
	model.NormalizeWorker(&rec.Worker)
}

// ListRecoverableWorkers returns queued/running records only, in creation order.
func (s *Store) ListRecoverableWorkers() ([]model.WorkerRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []model.WorkerRecord{}
	for _, id := range s.sortedTaskIDsLocked() {
		st := s.tasks[id]
		if st.rec.Status == "queued" || st.rec.Status == "running" {
			out = append(out, copyWorkerRecord(st.rec))
		}
	}
	return out, nil
}
