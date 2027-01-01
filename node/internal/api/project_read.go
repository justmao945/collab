package api

import (
	"errors"
	"net/http"
	"strings"

	"collab/node/internal/store"
)

type projectReadRequest struct {
	ProjectID string `json:"projectId"`
	NodeID    string `json:"nodeId"`
	Path      string `json:"path"`
	Offset    int    `json:"offset"`
	Limit     int    `json:"limit"`
}

// handleProjectReadRoute serves the Director's independent bounded project read route.
func (s *Node) handleProjectReadRoute(w http.ResponseWriter, r *http.Request) {
	var req projectReadRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	if req.ProjectID == "" {
		writeError(w, 400, "invalid_request", "projectId is required")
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
	limits := s.limits()
	result, rerr := readProjectFile(project.Root, s.st.CanonicalDataDir(), req.Path, req.Offset, req.Limit,
		limits.MaxReadBytes, limits.MaxReadLines, limits.MaxReadFileBytes, limits.MaxDirectoryEntries)
	if rerr != nil {
		writeError(w, rerr.Status, rerr.Code, rerr.Message)
		return
	}
	writeJSON(w, 200, result)
}
