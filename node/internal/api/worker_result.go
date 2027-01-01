package api

import (
	"errors"
	"net/http"

	"collab/node/internal/store"
)

type workerResultEvidence struct {
	Count int `json:"count"`
}

type workerResultResponse struct {
	RequestID    string               `json:"requestId"`
	WorkerID     string               `json:"workerId"`
	Title        string               `json:"title"`
	Status       string               `json:"status"`
	Result       string               `json:"result"`
	ChangedPaths []string             `json:"changedPaths"`
	TestEvidence workerResultEvidence `json:"testEvidence"`
	Error        string               `json:"error"`
	FinishedAt   string               `json:"finishedAt"`
}

// handleWorkerResult serves the bounded read-only result digest for a terminal
// Worker. It is the only route returning Worker-produced text (8 KiB cap) and
// is available only to paired devices on the sealed channel.
func (s *Node) handleWorkerResult(w http.ResponseWriter, r *http.Request, id string) {
	digest, err := s.st.WorkerResultDigest(id)
	switch {
	case errors.Is(err, store.ErrNotFound):
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	case errors.Is(err, store.ErrWorkerNotFinished):
		writeError(w, 409, "worker_not_finished", "worker has not finished")
		return
	case err != nil:
		writeError(w, 500, "internal_error", "failed to load worker result")
		return
	}
	paths := digest.ChangedPaths
	if paths == nil {
		paths = []string{}
	}
	writeJSON(w, 200, workerResultResponse{
		RequestID:    digest.RequestID,
		WorkerID:     digest.WorkerID,
		Title:        digest.Title,
		Status:       digest.Status,
		Result:       digest.Result,
		ChangedPaths: paths,
		TestEvidence: workerResultEvidence{Count: digest.TestEvidenceCount},
		Error:        digest.Error,
		FinishedAt:   digest.FinishedAt,
	})
}
