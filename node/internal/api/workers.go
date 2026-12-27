package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"collab/node/internal/agent"
	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func requestHash(v any) string {
	b, _ := json.Marshal(v)
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

// beginIdempotent inserts a pending request record or replays a completed
// response. It writes the HTTP response and returns false when handled.
func (s *Node) replayExistingIdempotent(w http.ResponseWriter, action, requestID string, body any) bool {
	hash := requestHash(body)
	rec, err := s.st.GetIdempotency(requestID)
	if errors.Is(err, store.ErrNotFound) {
		return false
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to read request idempotency")
		return true
	}
	if rec.Action != action || rec.RequestHash != hash {
		writeError(w, 409, "request_id_conflict", "requestId was already used for a different request")
		return true
	}
	if !rec.Completed {
		writeError(w, 409, "request_in_progress", "an identical request is still being processed")
		return true
	}
	writeRawJSON(w, rec.StatusCode, rec.Response)
	return true
}

func (s *Node) beginIdempotent(w http.ResponseWriter, action, requestID string, body any) bool {
	hash := requestHash(body)
	rec, exists, err := s.st.BeginIdempotency(requestID, action, hash)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to record request idempotency")
		return false
	}
	if !exists {
		return true
	}
	if rec.Action != action || rec.RequestHash != hash {
		writeError(w, 409, "request_id_conflict", "requestId was already used for a different request")
		return false
	}
	if !rec.Completed {
		writeError(w, 409, "request_in_progress", "an identical request is still being processed")
		return false
	}
	writeRawJSON(w, rec.StatusCode, rec.Response)
	return false
}

func errorResponseBody(code, message string) []byte {
	b, _ := json.Marshal(map[string]any{"error": map[string]string{"code": code, "message": message}})
	return b
}

func (s *Node) finishIdempotent(w http.ResponseWriter, requestID string, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		body = errorResponseBody("internal_error", "failed to encode response")
		status = 500
	}
	if err := s.st.CompleteIdempotency(requestID, status, body); err != nil {
		s.log("error", "idempotency", "complete request: "+err.Error())
	}
	writeRawJSON(w, status, body)
}

func (s *Node) finishIdempotentError(w http.ResponseWriter, requestID string, status int, code, message string) {
	body := errorResponseBody(code, redactString(message))
	if err := s.st.CompleteIdempotency(requestID, status, body); err != nil {
		s.log("error", "idempotency", "complete request error: "+err.Error())
	}
	writeRawJSON(w, status, body)
}

func (s *Node) writeWorkerError(w http.ResponseWriter, err error) {
	status, code, msg := workerErrorInfo(err)
	writeError(w, status, code, msg)
}

type createWorkerRequest struct {
	RequestID  string  `json:"requestId"`
	ProjectID  string  `json:"projectId"`
	ProfileID  string  `json:"profileId"`
	ModelAlias *string `json:"modelAlias"`
	Effort     *string `json:"effort"`
	Brief      string  `json:"brief"`
}

func deriveWorkerName(brief, fallback string) string {
	for _, line := range strings.Split(brief, "\n") {
		line = strings.TrimSpace(line)
		if line != "" {
			return truncateUTF8(line, 80)
		}
	}
	if fallback != "" {
		return fallback
	}
	return "worker"
}

// resolveWorkerEffort applies the effective effort precedence:
// explicit Worker request > Profile effort > Model catalog defaultEffort.
// An empty result means every source was blank, so only then may the provider
// runtime apply its own default. A non-empty result is validated against the
// selected Model's configurable efforts before it is snapshotted.
func resolveWorkerEffort(requested *string, profileEffort string, mc config.ModelConfig) (string, bool) {
	effort := ""
	if requested != nil {
		effort = strings.TrimSpace(*requested)
	}
	if effort == "" {
		effort = strings.TrimSpace(profileEffort)
	}
	if effort == "" {
		effort = strings.TrimSpace(mc.DefaultEffort)
	}
	if effort == "" {
		return "", true
	}
	if len(mc.Efforts) == 0 {
		return "", false
	}
	for _, allowed := range mc.Efforts {
		if allowed == effort {
			return effort, true
		}
	}
	return "", false
}

func (s *Node) handleListWorkers(w http.ResponseWriter, r *http.Request) {
	workers, err := s.st.ListWorkers()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to list workers")
		return
	}
	if workers == nil {
		workers = []model.Worker{}
	}
	writeJSON(w, 200, map[string]any{"workers": workers})
}

func (s *Node) handleGetWorker(w http.ResponseWriter, r *http.Request, id string) {
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	model.NormalizeWorker(&rec.Worker)
	writeJSON(w, 200, rec.Worker)
}

func (s *Node) handleCreateWorker(w http.ResponseWriter, r *http.Request) {
	var req createWorkerRequest
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.RequestID = strings.TrimSpace(req.RequestID)
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	req.ProfileID = strings.TrimSpace(req.ProfileID)
	req.Brief = strings.TrimSpace(req.Brief)
	if req.RequestID == "" || utf8.RuneCountInString(req.RequestID) > 200 {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	if req.ProjectID == "" || req.ProfileID == "" {
		writeError(w, 400, "invalid_request", "projectId and profileId are required")
		return
	}
	if req.Brief == "" {
		writeError(w, 400, "invalid_request", "brief is required")
		return
	}
	if int64(len(req.Brief)) > s.limits().MaxBriefBytes {
		writeError(w, 413, "brief_too_large", "brief exceeds size limit")
		return
	}

	s.createMu.Lock()
	defer s.createMu.Unlock()

	if s.replayExistingIdempotent(w, "worker.create", req.RequestID, req) {
		return
	}

	project, err := s.st.GetProject(req.ProjectID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "project_not_found", "project not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	profile, err := s.st.GetProfile(req.ProfileID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "profile_not_found", "profile not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load profile")
		return
	}
	if profile.Archived {
		writeError(w, 409, "profile_archived", "profile is archived")
		return
	}
	modelAlias := profile.ModelAlias
	if req.ModelAlias != nil && strings.TrimSpace(*req.ModelAlias) != "" {
		modelAlias = strings.TrimSpace(*req.ModelAlias)
	}
	mc, err := s.st.GetModel(modelAlias)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 400, "invalid_model", "modelAlias is not in the catalog")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load model")
		return
	}
	effort, effortOK := resolveWorkerEffort(req.Effort, profile.Effort, mc)
	if !effortOK {
		writeError(w, 400, "invalid_effort", "effort is not supported by the selected model")
		return
	}
	projectActive, err := s.st.CountActiveWorkers(req.ProjectID)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to count active workers")
		return
	}
	if projectActive >= project.MaxWorkers {
		writeError(w, 409, "worker_limit_reached", "project active worker limit reached")
		return
	}
	globalActive, err := s.st.CountActiveWorkers("")
	if err != nil {
		writeError(w, 500, "internal_error", "failed to count active workers")
		return
	}
	if globalActive >= s.limits().MaxActiveWorkers {
		writeError(w, 409, "worker_limit_reached", "global active worker limit reached")
		return
	}

	// Idempotency check happens after validation and under createMu so duplicate
	// concurrent creates serialize and replay the stored response.
	if !s.beginIdempotent(w, "worker.create", req.RequestID, req) {
		return
	}

	now := time.Now().UTC().Format(time.RFC3339Nano)
	workerID := idgen.UUID()
	contextWindow := 0
	if spec, ok := provider.Lookup(mc.Provider, mc.ModelID); ok {
		contextWindow = spec.ContextWindow
	}
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID:              workerID,
			ProjectID:       req.ProjectID,
			ProfileID:       profile.ID,
			ProfileRevision: profile.Revision,
			Name:            deriveWorkerName(req.Brief, profile.Name),
			ModelAlias:      modelAlias,
			ModelName:       mc.Name,
			Effort:          effort,
			Brief:           req.Brief,
			Status:          "queued",
			CurrentActivity: "",
			Turn:            0,
			CreatedAt:       now,
			UpdatedAt:       now,
			ContextWindow:   contextWindow,
			Result:          "",
			Error:           "",
			ChangedPaths:    []string{},
			TestEvidence:    []string{},
		},
		ProfilePrompt: profile.Prompt,
		SessionID:     idgen.UUID(),
		Provider:      mc.Provider,
		ModelID:       mc.ModelID,
	}
	response, err := json.Marshal(rec.Worker)
	if err != nil {
		_ = s.st.DeleteIdempotency(req.RequestID)
		writeError(w, 500, "internal_error", "failed to encode worker")
		return
	}
	if _, err := s.st.CreateWorkerIdempotent(&rec, req.RequestID, 201, response); err != nil {
		_ = s.st.DeleteIdempotency(req.RequestID)
		writeError(w, 500, "internal_error", "failed to create worker")
		return
	}
	s.supervisor.Start(rec.ID)
	writeRawJSON(w, 201, response)
	s.log("info", "worker", fmt.Sprintf("%s created project=%s profile=%s model=%s effort=%s", rec.ID, rec.ProjectID, rec.ProfileID, rec.ModelAlias, rec.Effort))
}

type steerRequest struct {
	RequestID string `json:"requestId"`
	Message   string `json:"message"`
}

type abortRequest struct {
	RequestID string `json:"requestId"`
}

func (s *Node) validateMutationRequestID(id string) (string, bool) {
	id = strings.TrimSpace(id)
	if id == "" || utf8.RuneCountInString(id) > 200 {
		return "", false
	}
	return id, true
}

func (s *Node) handleSteerWorker(w http.ResponseWriter, r *http.Request, id string, dev model.Device) {
	var req steerRequest
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	rid, ok := s.validateMutationRequestID(req.RequestID)
	if !ok {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	req.RequestID = rid
	if strings.TrimSpace(req.Message) == "" {
		writeError(w, 400, "invalid_request", "message is required")
		return
	}
	if int64(len(req.Message)) > s.limits().MaxMessageBytes {
		writeError(w, 413, "message_too_large", "message exceeds size limit")
		return
	}
	if !s.beginIdempotent(w, "worker.steer:"+id, req.RequestID, req) {
		return
	}
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		s.finishIdempotentError(w, req.RequestID, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		s.finishIdempotentError(w, req.RequestID, 500, "internal_error", "failed to load worker")
		return
	}
	_ = rec
	_, response, err := s.supervisor.SteerIdempotent(context.Background(), id, req.RequestID, req.Message)
	if err != nil {
		status, code, msg := workerErrorInfo(err)
		s.finishIdempotentError(w, req.RequestID, status, code, msg)
		return
	}
	writeRawJSON(w, 200, response)
}

func (s *Node) handleAbortWorker(w http.ResponseWriter, r *http.Request, id string, dev model.Device) {
	var req abortRequest
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	rid, ok := s.validateMutationRequestID(req.RequestID)
	if !ok {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	req.RequestID = rid
	if !s.beginIdempotent(w, "worker.abort:"+id, req.RequestID, req) {
		return
	}
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		s.finishIdempotentError(w, req.RequestID, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		s.finishIdempotentError(w, req.RequestID, 500, "internal_error", "failed to load worker")
		return
	}
	_ = rec
	worker, err := s.supervisor.Abort(context.Background(), id)
	if err != nil {
		status, code, msg := workerErrorInfo(err)
		s.finishIdempotentError(w, req.RequestID, status, code, msg)
		return
	}
	s.finishIdempotent(w, req.RequestID, 200, worker)
}

func workerErrorInfo(err error) (int, string, string) {
	switch {
	case errors.Is(err, agent.ErrNotRunning), errors.Is(err, store.ErrNotRunning):
		return 409, "worker_not_running", "worker is not running"
	case errors.Is(err, store.ErrNotFound):
		return 404, "worker_not_found", "worker not found"
	default:
		return 500, "internal_error", "worker operation failed"
	}
}
