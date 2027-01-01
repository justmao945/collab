package store

import (
	"errors"
	"time"
	"unicode/utf8"

	"collab/node/internal/redact"
)

const (
	// MaxResultDigestBytes caps the Worker result text returned by the bounded
	// result digest (including the truncation marker).
	MaxResultDigestBytes = 8 << 10
	// MaxResultDigestPaths caps the changedPaths list in the result digest.
	MaxResultDigestPaths = 64
	resultTruncatedMark  = "…[truncated]"
)

// ErrWorkerNotFinished is returned for queued/running Workers whose result
// digest must not be computed yet.
var ErrWorkerNotFinished = errors.New("worker not finished")

// WorkerResultDigest is the bounded, read-only projection of a terminal
// Worker's authoritative task JSONL state. It is computed on demand and never
// persisted or copied into any other file.
type WorkerResultDigest struct {
	RequestID         string
	WorkerID          string
	Title             string
	Status            string
	Result            string
	ChangedPaths      []string
	TestEvidenceCount int
	Error             string
	FinishedAt        string
}

// WorkerResultDigest derives the bounded result digest from the Worker state
// loaded from tasks/<workerId>.jsonl (read-only; no writes and no copy stored).
func (s *Store) WorkerResultDigest(id string) (WorkerResultDigest, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	st := s.tasks[id]
	if st == nil {
		return WorkerResultDigest{}, ErrNotFound
	}
	rec := st.rec
	if !isTerminalStatus(rec.Status) {
		return WorkerResultDigest{}, ErrWorkerNotFinished
	}
	out := WorkerResultDigest{
		WorkerID:          rec.ID,
		Title:             rec.Title,
		Status:            rec.Status,
		Result:            truncateDigestResult(rec.Result),
		TestEvidenceCount: len(rec.TestEvidence),
		FinishedAt:        normalizeFinishedAt(rec.FinishedAt),
	}
	if rec.Error != "" {
		out.Error = redact.Message(rec.Error, 500)
	}
	paths := rec.ChangedPaths
	if len(paths) > MaxResultDigestPaths {
		paths = paths[:MaxResultDigestPaths]
	}
	out.ChangedPaths = make([]string, 0, len(paths))
	out.ChangedPaths = append(out.ChangedPaths, paths...)
	for _, it := range st.idempotency {
		if it.Action == "worker.create" {
			out.RequestID = it.RequestID
			break
		}
	}
	return out, nil
}

func truncateDigestResult(s string) string {
	if len(s) <= MaxResultDigestBytes {
		return s
	}
	cut := MaxResultDigestBytes - len(resultTruncatedMark)
	if cut < 0 {
		cut = 0
	}
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + resultTruncatedMark
}

func normalizeFinishedAt(v string) string {
	if v == "" {
		return ""
	}
	if t, err := time.Parse(time.RFC3339Nano, v); err == nil {
		return t.UTC().Format(time.RFC3339)
	}
	return v
}
