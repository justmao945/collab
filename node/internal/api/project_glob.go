package api

import (
	"errors"
	"net/http"
	"os"
	"strings"

	"collab/node/internal/store"
)

type projectGlobRequest struct {
	ProjectID  string `json:"projectId"`
	Pattern    string `json:"pattern"`
	MaxResults int    `json:"maxResults"`
}

// handleProjectGlob serves bounded path-pattern matching on its own sealed route.
func (s *Node) handleProjectGlob(w http.ResponseWriter, r *http.Request) {
	var req projectGlobRequest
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
	if len(req.Pattern) > projectSearchMaxQueryBytes {
		writeError(w, 400, "invalid_request", "pattern exceeds 512 bytes")
		return
	}
	if req.MaxResults < 0 || req.MaxResults > projectSearchMaxResults {
		writeError(w, 400, "invalid_request", "maxResults must be 1-200")
		return
	}
	pattern, err := validateSearchGlob(req.Pattern)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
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
	root, err := os.OpenRoot(project.Root)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to open project root")
		return
	}
	defer root.Close()
	maxResults, _ := normalizeSearchLimits(s, req.MaxResults)
	matches, truncated, exceeded := runProjectGlob(root, pattern, maxResults)
	status := 200
	if exceeded {
		status = 413
	}
	writeJSON(w, status, map[string]any{"matches": matches, "truncated": truncated})
}
