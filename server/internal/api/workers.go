package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/idgen"
	"collab/server/internal/model"
	"collab/server/internal/omp"
	"collab/server/internal/store"
)

func (s *Server) runnerFor(rec model.WorkerRecord) *omp.Runner {
	s.runnersMu.Lock()
	defer s.runnersMu.Unlock()
	if r, ok := s.runners[rec.ID]; ok {
		return r
	}
	root := ""
	if p, ok := s.cfg.LookupProject(rec.ProjectID); ok {
		root = p.Root
	}
	cfg := omp.RunnerConfig{
		ProjectRoot:    root,
		SessionDir:     rec.SessionDir,
		ProfilePrompt:  rec.ProfilePrompt,
		OMPPath:        s.cfg.OMPPath,
		StartTimeout:   s.cfg.Limits.StartTimeout(),
		CommandTimeout: s.cfg.Limits.CommandTimeout(),
		AbortGrace:     s.cfg.Limits.AbortGrace(),
		ParkGrace:      s.cfg.Limits.ParkGrace(),
		Save: func(r *model.WorkerRecord) error {
			_, err := s.st.UpdateWorker(r)
			return err
		},
		OnSteerAccepted: func(workerID, requestID, message string) {
			if err := s.st.AddWorkerSteer(requestID, workerID, message); err != nil {
				s.log("error", "worker", fmt.Sprintf("%s: persist steer acceptance: %v", workerID, err))
				return
			}
			_, _ = s.st.EmitEvent("worker.steer_accepted", workerID, map[string]string{
				"requestId": requestID, "message": message,
			})
			s.log("info", "worker", fmt.Sprintf("%s: steer accepted request=%s", workerID, requestID))
		},
		OnSteerApplied: func(workerID, requestID string) {
			st, err := s.st.MarkWorkerSteerApplied(requestID)
			if err != nil {
				s.log("error", "worker", fmt.Sprintf("%s: mark steer applied: %v", workerID, err))
				return
			}
			_, _ = s.st.EmitEvent("worker.steer_applied", workerID, map[string]string{
				"requestId": requestID, "message": st.Message,
			})
			s.log("info", "worker", fmt.Sprintf("%s: steer applied request=%s", workerID, requestID))
		},
		Log: func(level, source, message string) {
			s.log(level, source, message)
		},
	}
	r := omp.NewRunner(rec, cfg)
	s.runners[rec.ID] = r
	return r
}

func requestHash(v any) string {
	b, _ := json.Marshal(v)
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

// beginIdempotent inserts a pending request record or replays a completed
// response. It writes the HTTP response and returns false when handled.
func (s *Server) replayExistingIdempotent(w http.ResponseWriter, action, requestID string, body any) bool {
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

func (s *Server) beginIdempotent(w http.ResponseWriter, action, requestID string, body any) bool {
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

func (s *Server) finishIdempotent(w http.ResponseWriter, requestID string, status int, v any) {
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

func (s *Server) finishIdempotentError(w http.ResponseWriter, requestID string, status int, code, message string) {
	body := errorResponseBody(code, redactString(message))
	if err := s.st.CompleteIdempotency(requestID, status, body); err != nil {
		s.log("error", "idempotency", "complete request error: "+err.Error())
	}
	writeRawJSON(w, status, body)
}

func (s *Server) writeRunnerError(w http.ResponseWriter, action string, err error) {
	msg := redactString(err.Error())
	if len(msg) > 1000 {
		msg = msg[:1000] + "…"
	}
	switch {
	case errors.Is(err, omp.ErrNotRunning):
		writeError(w, 409, "worker_not_running", "worker is not running")
	case errors.Is(err, omp.ErrRPC):
		if action == "steer" {
			writeError(w, 502, "steer_failed", msg)
		} else {
			writeError(w, 502, "omp_failed", msg)
		}
	default:
		writeError(w, 500, "internal_error", "worker operation failed")
	}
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

func (s *Server) handleListWorkers(w http.ResponseWriter, r *http.Request) {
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

func (s *Server) handleGetWorker(w http.ResponseWriter, r *http.Request, id string) {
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

func (s *Server) handleCreateWorker(w http.ResponseWriter, r *http.Request) {
	var req createWorkerRequest
	if err := decodeBody(r, &req, s.cfg.Limits.MaxRequestBytes); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.RequestID = strings.TrimSpace(req.RequestID)
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	req.ProfileID = strings.TrimSpace(req.ProfileID)
	req.Brief = strings.TrimSpace(req.Brief)
	if req.RequestID == "" || len(req.RequestID) > 200 {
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
	if int64(len(req.Brief)) > s.cfg.Limits.MaxBriefBytes {
		writeError(w, 413, "brief_too_large", "brief exceeds size limit")
		return
	}

	s.createMu.Lock()
	defer s.createMu.Unlock()

	if s.replayExistingIdempotent(w, "worker.create", req.RequestID, req) {
		return
	}

	project, ok := s.cfg.LookupProject(req.ProjectID)
	if !ok {
		writeError(w, 404, "project_not_found", "project not found")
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
	mc, ok := s.cfg.LookupModel(modelAlias)
	if !ok {
		writeError(w, 400, "invalid_model", "modelAlias is not in the catalog")
		return
	}
	effort := profile.Effort
	if req.Effort != nil {
		effort = strings.TrimSpace(*req.Effort)
	}
	if effort != "" {
		found := false
		for _, e := range mc.Efforts {
			if e == effort {
				found = true
				break
			}
		}
		if !found {
			writeError(w, 400, "invalid_effort", "effort is not supported by the selected model")
			return
		}
	}
	toolPolicy := profile.ToolPolicy
	if toolPolicy != config.ToolPolicyReadOnly && toolPolicy != config.ToolPolicyReadWrite {
		writeError(w, 400, "invalid_tool_policy", "profile toolPolicy is invalid")
		return
	}
	if !config.PolicyAllows(mc.MaxToolPolicy, toolPolicy) {
		writeError(w, 400, "tool_policy_not_allowed", "model maxToolPolicy does not allow this toolPolicy")
		return
	}
	if toolPolicy == config.ToolPolicyReadWrite && !project.AllowWrite {
		writeError(w, 403, "write_not_allowed", "project does not allow read_write workers")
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
	if globalActive >= s.cfg.Limits.MaxActiveWorkers {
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
			ToolPolicy:      toolPolicy,
			Brief:           req.Brief,
			Status:          "queued",
			CurrentActivity: "",
			Turn:            0,
			CreatedAt:       now,
			UpdatedAt:       now,
			Result:          "",
			Error:           "",
			ChangedPaths:    []string{},
			TestEvidence:    []string{},
		},
		ProfilePrompt: profile.Prompt,
		SessionID:     idgen.UUID(),
		SessionDir:    filepath.Join(s.cfg.DataDir, "sessions", workerID),
		Provider:      mc.Provider,
		ModelID:       mc.ModelID,
	}
	if _, err := s.st.CreateWorker(&rec); err != nil {
		_ = s.st.DeleteIdempotency(req.RequestID)
		writeError(w, 500, "internal_error", "failed to create worker")
		return
	}
	s.finishIdempotent(w, req.RequestID, 201, rec.Worker)
	s.log("info", "worker", fmt.Sprintf("%s created project=%s profile=%s model=%s policy=%s", rec.ID, rec.ProjectID, rec.ProfileID, rec.ModelAlias, rec.ToolPolicy))

	runner := s.runnerFor(rec)
	runner.Start()
}

type steerRequest struct {
	RequestID string `json:"requestId"`
	Message   string `json:"message"`
}

type abortRequest struct {
	RequestID string `json:"requestId"`
}

func (s *Server) validateMutationRequestID(id string) (string, bool) {
	id = strings.TrimSpace(id)
	if id == "" || len(id) > 200 {
		return "", false
	}
	return id, true
}

func (s *Server) handleSteerWorker(w http.ResponseWriter, r *http.Request, id string, dev model.Device) {
	var req steerRequest
	if err := decodeBody(r, &req, s.cfg.Limits.MaxRequestBytes); err != nil {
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
	if int64(len(req.Message)) > s.cfg.Limits.MaxMessageBytes {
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
	runner := s.runnerFor(rec)
	worker, err := runner.Steer(context.Background(), req.RequestID, req.Message)
	if err != nil {
		status, code, msg := runnerErrorInfo("steer", err)
		s.finishIdempotentError(w, req.RequestID, status, code, msg)
		return
	}
	s.finishIdempotent(w, req.RequestID, 200, worker)
}

func (s *Server) handleAbortWorker(w http.ResponseWriter, r *http.Request, id string, dev model.Device) {
	var req abortRequest
	if err := decodeBody(r, &req, s.cfg.Limits.MaxRequestBytes); err != nil {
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
	runner := s.runnerFor(rec)
	worker, err := runner.Abort(context.Background())
	if err != nil {
		status, code, msg := runnerErrorInfo("abort", err)
		s.finishIdempotentError(w, req.RequestID, status, code, msg)
		return
	}
	s.finishIdempotent(w, req.RequestID, 200, worker)
}

func runnerErrorInfo(action string, err error) (int, string, string) {
	msg := redactString(err.Error())
	if len(msg) > 1000 {
		msg = msg[:1000] + "…"
	}
	switch {
	case errors.Is(err, omp.ErrNotRunning):
		return 409, "worker_not_running", "worker is not running"
	case errors.Is(err, omp.ErrRPC):
		if action == "steer" {
			return 502, "steer_failed", msg
		}
		return 502, "omp_failed", msg
	default:
		return 500, "internal_error", "worker operation failed"
	}
}
