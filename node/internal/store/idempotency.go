package store

import (
	"encoding/json"
	"errors"
	"fmt"

	"collab/node/internal/model"
)

// BeginIdempotency reserves a process-local pending request or returns an
// existing completed/pending record. Pending reservations never survive crash.
func (s *Store) BeginIdempotency(requestID, action, hash, ownerID string) (model.IdempotencyRecord, bool, error) {
	if requestID == "" || action == "" || hash == "" {
		return model.IdempotencyRecord{}, false, errors.New("invalid idempotency key")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if entry, ok := s.idem[requestID]; ok {
		return entry.rec, true, nil
	}
	if p, ok := s.pending[requestID]; ok {
		return p.rec, true, nil
	}
	rec := model.IdempotencyRecord{RequestID: requestID, Action: action, RequestHash: hash, Completed: false}
	s.pending[requestID] = pendingRequest{rec: rec, workerID: ownerID}
	return rec, false, nil
}

// GetIdempotency returns a completed record or an in-flight pending one.
func (s *Store) GetIdempotency(requestID string) (model.IdempotencyRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if entry, ok := s.idem[requestID]; ok {
		return entry.rec, nil
	}
	if p, ok := s.pending[requestID]; ok {
		return p.rec, nil
	}
	return model.IdempotencyRecord{}, ErrNotFound
}

// CompleteIdempotency appends a completed idempotency record to the owner
// task's JSONL and clears the pending reservation.
func (s *Store) CompleteIdempotency(ownerID, requestID string, status int, response []byte) error {
	if status < 100 || status > 599 || !json.Valid(response) {
		return errors.New("invalid idempotency response")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	pending, ok := s.pending[requestID]
	if !ok {
		if _, done := s.idem[requestID]; done {
			return nil
		}
		return ErrNotFound
	}
	if ownerID == "" {
		ownerID = pending.workerID
	}
	if ownerID == "" {
		ownerID = pending.workerID
	}
	if pending.workerID != "" && ownerID != pending.workerID {
		return ErrRequestConflict
	}
	delete(s.pending, requestID)
	if ownerID == "" {
		return fmt.Errorf("no owning task for requestId %q", requestID)
	}
	st := s.tasks[ownerID]
	if st == nil {
		return ErrNotFound
	}
	ts := nowUTC()
	it := taskIdempotency{
		RequestID: requestID, Action: pending.rec.Action, RequestHash: pending.rec.RequestHash,
		StatusCode: status, Response: string(response), CreatedAt: ts,
	}
	for _, existing := range st.idempotency {
		if existing.RequestID == requestID {
			return nil
		}
	}
	ops := []taskOp{{Op: "idempotency.put", Idempotency: &it}}
	return s.commitTaskOpsLocked(st, ops, false)
}

// DeleteIdempotency drops a process-local pending reservation (used only when
// an operation fails before creating its owning task).
func (s *Store) DeleteIdempotency(requestID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.pending, requestID)
	return nil
}
