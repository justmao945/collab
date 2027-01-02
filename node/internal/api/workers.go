package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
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

func errorResponseBody(code, message string) []byte {
	b, _ := json.Marshal(map[string]any{"error": map[string]string{"code": code, "message": message}})
	return b
}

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

func (s *Node) beginIdempotent(w http.ResponseWriter, action, requestID string, body any, ownerID string) bool {
	hash := requestHash(body)
	rec, exists, err := s.st.BeginIdempotency(requestID, action, hash, ownerID)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to reserve request idempotency")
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

func (s *Node) finishIdempotent(w http.ResponseWriter, ownerID, requestID string, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		body = errorResponseBody("internal_error", "failed to encode response")
		status = 500
	}
	if err := s.st.CompleteIdempotency(ownerID, requestID, status, body); err != nil {
		s.log("error", "idempotency", "complete request failed")
	}
	writeRawJSON(w, status, body)
}

func (s *Node) finishIdempotentError(w http.ResponseWriter, ownerID, requestID string, status int, code, message string) {
	body := errorResponseBody(code, redactString(message))
	if err := s.st.CompleteIdempotency(ownerID, requestID, status, body); err != nil {
		s.log("error", "idempotency", "complete request error failed")
	}
	writeRawJSON(w, status, body)
}

type createWorkerRequest struct {
	RequestID string `json:"requestId"`
	ProjectID string `json:"projectId"`
	ProfileID string `json:"profileId"`
	Title     string `json:"title"`
	Brief     string `json:"brief"`
	Model     string `json:"model,omitempty"`
	Effort    string `json:"effort,omitempty"`
}

func (s *Node) handleListWorkers(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	limit := 100
	if v := strings.TrimSpace(q.Get("limit")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 200 {
			writeError(w, 400, "invalid_request", "limit must be 1-200")
			return
		}
		limit = n
	}
	activeOnly := false
	if v := strings.TrimSpace(q.Get("active")); v != "" {
		switch strings.ToLower(v) {
		case "1", "true":
			activeOnly = true
		case "0", "false":
			activeOnly = false
		default:
			writeError(w, 400, "invalid_request", "active must be true or false")
			return
		}
	}
	after := strings.TrimSpace(q.Get("after"))
	summaries, next, err := s.st.ListWorkerSummaries(activeOnly, after, limit)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 400, "invalid_request", "invalid after cursor")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to list workers")
		return
	}
	if summaries == nil {
		summaries = []model.WorkerSummary{}
	}
	s.fillResourceCounts(summaries)
	writeJSON(w, 200, map[string]any{"workers": summaries, "nextCursor": next})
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
	summary := rec.Summary(time.Now().UTC())
	s.fillResourceCount(&summary)
	writeJSON(w, 200, summary)
}

func (s *Node) handleCreateWorker(w http.ResponseWriter, r *http.Request) {
	var req createWorkerRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.RequestID = strings.TrimSpace(req.RequestID)
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	req.ProfileID = strings.TrimSpace(req.ProfileID)
	req.Title = strings.TrimSpace(req.Title)
	req.Brief = strings.TrimSpace(req.Brief)
	if req.RequestID == "" || utf8.RuneCountInString(req.RequestID) > 200 {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	if req.ProjectID == "" || req.ProfileID == "" {
		writeError(w, 400, "invalid_request", "projectId and profileId are required")
		return
	}
	if !model.ValidWorkerTitle(req.Title) {
		writeError(w, 400, "invalid_request", "title is required (1-80 characters, no control characters)")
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
	profileDef, ok := config.FindAgent(s.resolvedAgents(), req.ProfileID)
	if !ok {
		writeError(w, 404, "profile_not_found", "profile not found")
		return
	}
	profileDef, err = config.ApplyBuiltinModelOverride(profileDef, req.Model, req.Effort)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", redactString(err.Error()))
		return
	}
	isOmp := profileDef.Executor == "omp"
	var spec provider.Spec
	if isOmp {
		if _, err := config.ResolveOmpBinary(s.settings.Omp); err != nil {
			writeError(w, 409, "provider_not_configured", "omp binary is not configured or not resolvable")
			return
		}
	} else {
		var ok bool
		spec, ok = provider.Lookup(profileDef.Provider, profileDef.ModelID)
		if !ok {
			writeError(w, 500, "internal_error", "built-in agent model is not supported")
			return
		}
		if _, ok := s.st.ProviderKey(profileDef.Provider); !ok {
			writeError(w, 409, "provider_not_configured", "selected provider key is not configured")
			return
		}
	}
	active, err := s.st.CountActiveWorkers("")
	if err != nil {
		writeError(w, 500, "internal_error", "failed to count active workers")
		return
	}
	if active >= s.limits().MaxActiveWorkers {
		writeError(w, 409, "worker_limit_reached", "global active worker limit reached")
		return
	}
	if isOmp {
		ompActive, err := s.st.CountActiveOmpWorkers()
		if err != nil {
			writeError(w, 500, "internal_error", "failed to count omp workers")
			return
		}
		if ompActive >= config.MaxConcurrentOmpWorkers {
			writeError(w, 409, "worker_limit_reached", "omp active worker limit reached")
			return
		}
	}
	if !s.beginIdempotent(w, "worker.create", req.RequestID, req, "") {
		return
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	modelAlias, modelName, effort := profileDef.ModelAlias, profileDef.ModelName, profileDef.Effort
	providerID, modelID := profileDef.Provider, profileDef.ModelID
	executor := ""
	contextWindow := 0
	contextThresholdPercent := 0
	if isOmp {
		executor = "omp"
		providerID = "omp"
	} else {
		contextWindow = spec.ContextWindow
		contextThresholdPercent = profileDef.ContextThresholdPercent
	}
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID:              idgen.UUID(),
			ProjectID:       project.ID,
			ProfileID:       profileDef.ID,
			ProfileRevision: profileDef.Revision,
			Name:            profileDef.Name,
			Title:           req.Title,
			ModelAlias:      modelAlias,
			ModelName:       modelName,
			Effort:          effort,
			Brief:           req.Brief,
			Status:          "queued",
			Turn:            0,
			CreatedAt:       now,
			UpdatedAt:       now,
			ContextWindow:   contextWindow,
			ChangedPaths:    []string{},
			TestEvidence:    []string{},
		},
		ProjectName:             project.Name(),
		ProjectRoot:             project.Root,
		ProfileName:             profileDef.Name,
		ProfilePrompt:           profileDef.Prompt,
		SessionID:               idgen.UUID(),
		Tier:                    profileDef.Tier,
		Executor:                executor,
		Provider:                providerID,
		ModelID:                 modelID,
		ContextThresholdPercent: contextThresholdPercent,
		OmpResolvedModel:        profileDef.ModelResolved,
	}
	response, err := json.Marshal(rec.Summary(time.Now().UTC()))
	if err != nil {
		_ = s.st.DeleteIdempotency(req.RequestID)
		writeError(w, 500, "internal_error", "failed to encode worker")
		return
	}
	if err := s.st.CreateWorkerIdempotent(&rec, req.RequestID, 201, response); err != nil {
		_ = s.st.DeleteIdempotency(req.RequestID)
		s.log("error", "worker", "create task failed")
		writeError(w, 500, "internal_error", "failed to create worker")
		return
	}
	s.supervisor.Start(rec.ID)
	writeRawJSON(w, 201, response)
	s.log("info", "worker", fmt.Sprintf("%s created project=%s profile=%s", rec.ID, rec.ProjectID, rec.ProfileID))
}

type steerRequest struct {
	RequestID string `json:"requestId"`
	Message   string `json:"message"`
}

type abortRequest struct {
	RequestID string `json:"requestId"`
}

func validateMutationRequestID(id string) (string, bool) {
	id = strings.TrimSpace(id)
	if id == "" || utf8.RuneCountInString(id) > 200 {
		return "", false
	}
	return id, true
}

func (s *Node) handleSteerWorker(w http.ResponseWriter, r *http.Request, id string) {
	var req steerRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	rid, ok := validateMutationRequestID(req.RequestID)
	if !ok {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	req.RequestID = rid
	req.Message = strings.TrimSpace(req.Message)
	if req.Message == "" {
		writeError(w, 400, "invalid_request", "message is required")
		return
	}
	if int64(len(req.Message)) > s.limits().MaxMessageBytes {
		writeError(w, 413, "message_too_large", "message exceeds size limit")
		return
	}
	if _, err := s.st.GetWorker(id); errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	} else if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	action := "worker.steer:" + id
	if !s.beginIdempotent(w, action, req.RequestID, req, id) {
		return
	}
	_, response, err := s.supervisor.SteerIdempotent(context.Background(), id, req.RequestID, req.Message)
	if err != nil {
		status, code, msg := workerErrorInfo(err)
		s.finishIdempotentError(w, id, req.RequestID, status, code, msg)
		return
	}
	writeRawJSON(w, 200, response)
}

func (s *Node) handleAbortWorker(w http.ResponseWriter, r *http.Request, id string) {
	var req abortRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	rid, ok := validateMutationRequestID(req.RequestID)
	if !ok {
		writeError(w, 400, "invalid_request", "requestId is required (max 200 characters)")
		return
	}
	req.RequestID = rid
	if _, err := s.st.GetWorker(id); errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	} else if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	action := "worker.abort:" + id
	if !s.beginIdempotent(w, action, req.RequestID, req, id) {
		return
	}
	if _, err := s.supervisor.Abort(context.Background(), id); err != nil {
		status, code, msg := workerErrorInfo(err)
		s.finishIdempotentError(w, id, req.RequestID, status, code, msg)
		return
	}
	rec, err := s.st.GetWorker(id)
	if err != nil {
		s.finishIdempotentError(w, id, req.RequestID, 500, "internal_error", "failed to load worker")
		return
	}
	s.finishIdempotent(w, id, req.RequestID, 200, rec.Summary(time.Now().UTC()))
}

func workerErrorInfo(err error) (int, string, string) {
	switch {
	case errors.Is(err, agent.ErrNotRunning), errors.Is(err, store.ErrNotRunning):
		return 409, "worker_not_running", "worker is not running"
	case errors.Is(err, store.ErrNotFound):
		return 404, "worker_not_found", "worker not found"
	case errors.Is(err, store.ErrRequestConflict):
		return 409, "request_id_conflict", "requestId was already used for a different request"
	default:
		return 500, "internal_error", "worker operation failed"
	}
}
