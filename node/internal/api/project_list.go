package api

import "net/http"

type projectListRequest struct {
	NodeID string `json:"nodeId"`
}

// handleProjectList serves the Director's read-only project list route.
func (s *Node) handleProjectList(w http.ResponseWriter, r *http.Request) {
	var req projectListRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	s.handleListProjects(w, r)
}
