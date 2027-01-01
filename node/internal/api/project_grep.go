package api

import (
	"net/http"
	"regexp"
)

// handleProjectGrep serves regexp project text search on its own sealed route.
func (s *Node) handleProjectGrep(w http.ResponseWriter, r *http.Request) {
	req, root, ok := s.decodeTextSearchRequest(w, r, "project_grep")
	if !ok {
		return
	}
	defer root.Close()
	compiled, err := regexp.Compile(req.Query)
	if err != nil {
		writeError(w, 400, "invalid_request", "query is not a valid regular expression")
		return
	}
	globFilter, err := validateOptionalGlob(req.Glob)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	maxResults, maxFileBytes := normalizeSearchLimits(s, req.MaxResults)
	matches, truncated, exceeded := runProjectSearch(root, compiled, globFilter, maxResults, maxFileBytes)
	status := 200
	if exceeded {
		status = 413
	}
	writeJSON(w, status, map[string]any{"matches": matches, "truncated": truncated})
}
