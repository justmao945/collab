package store

import (
	"encoding/json"
	"fmt"
	"time"

	"collab/node/internal/model"
)

func (s *Store) appendSteerOpsLocked(st *taskState, steer model.WorkerSteer, idem *taskIdempotency) error {
	steers := append(append([]model.WorkerSteer{}, st.steers...), steer)
	ops := []taskOp{{Op: "steers.put", Steers: &steers}}
	if idem != nil {
		ops = append(ops, taskOp{Op: "idempotency.put", Idempotency: idem})
	}
	return s.commitTaskOpsLocked(st, ops, false)
}

// AcceptWorkerSteer records an accepted steer while the Worker is running.
func (s *Store) AcceptWorkerSteer(requestID, workerID, message string) (model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return model.WorkerSteer{}, ErrNotFound
	}
	if st.rec.Status != "running" {
		return model.WorkerSteer{}, ErrNotRunning
	}
	for _, existing := range st.steers {
		if existing.RequestID == requestID {
			return existing, nil
		}
	}
	steer := model.WorkerSteer{
		RequestID: requestID, WorkerID: workerID, Message: message,
		AcceptedAt: nowUTC(),
	}
	if err := s.appendSteerOpsLocked(st, steer, nil); err != nil {
		return model.WorkerSteer{}, err
	}
	return steer, nil
}

// AcceptWorkerSteerIdempotent atomically persists the accepted steer and its
// completed WorkerSummary response in the owning task file.
func (s *Store) AcceptWorkerSteerIdempotent(requestID, workerID, message string) (model.Worker, []byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return model.Worker{}, nil, ErrNotFound
	}
	if st.rec.Status != "running" {
		return model.Worker{}, nil, ErrNotRunning
	}
	pending, ok := s.pending[requestID]
	if !ok {
		return model.Worker{}, nil, ErrRequestConflict
	}
	if pending.workerID != "" && pending.workerID != workerID {
		return model.Worker{}, nil, ErrRequestConflict
	}
	steer := model.WorkerSteer{
		RequestID: requestID, WorkerID: workerID, Message: message,
		AcceptedAt: nowUTC(),
	}
	response, err := json.Marshal(st.rec.Summary(time.Now().UTC()))
	if err != nil {
		return model.Worker{}, nil, err
	}
	idem := taskIdempotency{
		RequestID: requestID, Action: pending.rec.Action, RequestHash: pending.rec.RequestHash,
		StatusCode: 200, Response: string(response), CreatedAt: steer.AcceptedAt,
	}
	if err := s.appendSteerOpsLocked(st, steer, &idem); err != nil {
		return model.Worker{}, nil, err
	}
	delete(s.pending, requestID)
	return copyWorker(st.rec.Worker), response, nil
}

// ApplyWorkerSteersWithContext atomically marks pending steers applied in
// acceptance order and appends their user messages to durable context.
func (s *Store) ApplyWorkerSteersWithContext(workerID string) ([]model.WorkerSteer, []model.ContextMessage, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return nil, nil, ErrNotFound
	}
	if st.rec.Status != "running" {
		return nil, nil, ErrNotRunning
	}
	if st.context == nil {
		return nil, nil, fmt.Errorf("%w: missing context header", ErrContextState)
	}
	if st.context.AwaitingModel {
		return nil, nil, fmt.Errorf("%w: steer apply while awaiting model", ErrContextState)
	}
	for _, row := range st.context.ToolCalls {
		if row.State != model.ToolCallDone {
			return nil, nil, fmt.Errorf("%w: steer apply with unresolved tool ledger rows", ErrContextState)
		}
	}
	now := nowUTC()
	newSteers := append([]model.WorkerSteer{}, st.steers...)
	applied := []model.WorkerSteer{}
	messages := []model.ContextMessage{}
	for i := range newSteers {
		if newSteers[i].AppliedAt != "" {
			continue
		}
		newSteers[i].AppliedAt = now
		applied = append(applied, newSteers[i])
		messages = append(messages, model.ContextMessage{Role: "user", Content: newSteers[i].Message})
	}
	if len(applied) == 0 {
		return nil, nil, nil
	}
	ops := []taskOp{
		{Op: "steers.put", Steers: &newSteers},
		{Op: "context.messages_append", Messages: &messages},
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return nil, nil, err
	}
	return applied, messages, nil
}

// ApplyOmpSteers marks all accepted pending steers applied in acceptance
// order and appends their user messages to the persisted omp context.
func (s *Store) ApplyOmpSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return nil, ErrNotFound
	}
	if st.rec.Status != "running" {
		return nil, ErrNotRunning
	}
	now := nowUTC()
	newSteers := append([]model.WorkerSteer{}, st.steers...)
	applied := []model.WorkerSteer{}
	messages := []model.ContextMessage{}
	for i := range newSteers {
		if newSteers[i].AppliedAt != "" {
			continue
		}
		newSteers[i].AppliedAt = now
		applied = append(applied, newSteers[i])
		messages = append(messages, model.ContextMessage{Role: "user", Content: newSteers[i].Message})
	}
	if len(applied) == 0 {
		return nil, nil
	}
	ops := []taskOp{{Op: "steers.put", Steers: &newSteers}}
	if st.context != nil {
		ops = append(ops, taskOp{Op: "context.messages_append", Messages: &messages})
	}
	if err := s.commitTaskOpsLocked(st, ops, false); err != nil {
		return nil, err
	}
	return applied, nil
}

// ListWorkerSteers returns accepted steers in acceptance order.
func (s *Store) ListWorkerSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return nil, ErrNotFound
	}
	return append([]model.WorkerSteer{}, st.steers...), nil
}

// ListPendingSteers returns accepted but unapplied steers in acceptance order.
func (s *Store) ListPendingSteers(workerID string) ([]model.WorkerSteer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[workerID]
	if st == nil {
		return nil, ErrNotFound
	}
	out := []model.WorkerSteer{}
	for _, stv := range st.steers {
		if stv.AppliedAt == "" {
			out = append(out, stv)
		}
	}
	return out, nil
}
