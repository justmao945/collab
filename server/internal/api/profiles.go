package api

import (
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"

	"collab/server/internal/config"
	"collab/server/internal/idgen"
	"collab/server/internal/model"
	"collab/server/internal/store"
)

type requestError struct {
	Status  int
	Code    string
	Message string
}

func (e *requestError) Error() string { return e.Code + ": " + e.Message }

type profileInput struct {
	Slug             string `json:"slug"`
	Name             string `json:"name"`
	IntendedUse      string `json:"intendedUse"`
	Prompt           string `json:"prompt"`
	ModelAlias       string `json:"modelAlias"`
	Effort           string `json:"effort"`
	ToolPolicy       string `json:"toolPolicy"`
	DefaultProjectID string `json:"defaultProjectId"`
	Revision         int    `json:"revision"`
}

func slugify(s string) string {
	var b strings.Builder
	lastDash := false
	for _, r := range strings.ToLower(strings.TrimSpace(s)) {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') {
			b.WriteRune(r)
			lastDash = false
		} else if !lastDash && b.Len() > 0 {
			b.WriteByte('-')
			lastDash = true
		}
	}
	out := strings.Trim(b.String(), "-")
	if len(out) > 64 {
		out = strings.Trim(out[:64], "-")
	}
	if out == "" {
		out = "profile"
	}
	return out
}

func validSlug(s string) bool {
	if len(s) == 0 || len(s) > 64 {
		return false
	}
	if !((s[0] >= 'a' && s[0] <= 'z') || (s[0] >= '0' && s[0] <= '9')) {
		return false
	}
	for _, r := range s {
		if !((r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-') {
			return false
		}
	}
	return true
}

func (s *Server) validateProfileInput(in profileInput, existing *model.Profile) (model.Profile, *requestError) {
	p := model.Profile{}
	p.Name = strings.TrimSpace(in.Name)
	if p.Name == "" || len(p.Name) > 100 {
		return p, &requestError{400, "invalid_request", "name must be 1-100 characters"}
	}
	p.IntendedUse = strings.TrimSpace(in.IntendedUse)
	if len(p.IntendedUse) > 500 {
		return p, &requestError{400, "invalid_request", "intendedUse must be at most 500 characters"}
	}
	p.Prompt = in.Prompt
	if int64(len(p.Prompt)) > s.cfg.Limits.MaxPromptBytes {
		return p, &requestError{413, "prompt_too_large", "prompt exceeds size limit"}
	}
	p.ModelAlias = strings.TrimSpace(in.ModelAlias)
	if p.ModelAlias == "" {
		return p, &requestError{400, "invalid_model", "modelAlias is required"}
	}
	mc, ok := s.cfg.LookupModel(p.ModelAlias)
	if !ok {
		return p, &requestError{400, "invalid_model", "modelAlias is not in the catalog"}
	}
	p.Effort = strings.TrimSpace(in.Effort)
	if p.Effort != "" {
		if len(mc.Efforts) == 0 {
			return p, &requestError{400, "invalid_effort", "model has no configurable efforts"}
		}
		found := false
		for _, e := range mc.Efforts {
			if e == p.Effort {
				found = true
				break
			}
		}
		if !found {
			return p, &requestError{400, "invalid_effort", "effort is not supported by the selected model"}
		}
	}
	p.ToolPolicy = strings.TrimSpace(in.ToolPolicy)
	if p.ToolPolicy == "" {
		p.ToolPolicy = config.ToolPolicyReadOnly
	}
	if p.ToolPolicy != config.ToolPolicyReadOnly && p.ToolPolicy != config.ToolPolicyReadWrite {
		return p, &requestError{400, "invalid_tool_policy", "toolPolicy must be read_only or read_write"}
	}
	if !config.PolicyAllows(mc.MaxToolPolicy, p.ToolPolicy) {
		return p, &requestError{400, "tool_policy_not_allowed", "model maxToolPolicy does not allow this toolPolicy"}
	}
	p.DefaultProjectID = strings.TrimSpace(in.DefaultProjectID)
	if p.DefaultProjectID != "" {
		if _, ok := s.cfg.LookupProject(p.DefaultProjectID); !ok {
			return p, &requestError{400, "invalid_project", "defaultProjectId is not a configured project"}
		}
	}
	p.Slug = strings.ToLower(strings.TrimSpace(in.Slug))
	if p.Slug == "" {
		if existing != nil && existing.Slug != "" {
			p.Slug = existing.Slug
		} else {
			p.Slug = slugify(p.Name)
		}
	}
	if !validSlug(p.Slug) {
		return p, &requestError{400, "invalid_slug", "slug must be lowercase letters, digits, and hyphens (max 64)"}
	}
	p.Revision = in.Revision
	return p, nil
}

func (s *Server) handleListProfiles(w http.ResponseWriter, r *http.Request) {
	profiles, err := s.st.ListProfiles()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to list profiles")
		return
	}
	writeJSON(w, 200, map[string]any{"profiles": profiles})
}

func (s *Server) handleCreateProfile(w http.ResponseWriter, r *http.Request) {
	var in profileInput
	if err := decodeBody(r, &in, s.cfg.Limits.MaxRequestBytes); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	p, verr := s.validateProfileInput(in, nil)
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	p.ID = idgen.UUID()
	if err := s.st.CreateProfile(&p); err != nil {
		switch {
		case errors.Is(err, store.ErrSlugConflict):
			writeError(w, 409, "slug_conflict", "profile slug already exists")
		case errors.Is(err, store.ErrLimit):
			writeError(w, 409, "profile_limit_reached", "profile limit reached")
		default:
			writeError(w, 500, "internal_error", "failed to create profile")
		}
		return
	}
	writeJSON(w, 201, p)
}

func (s *Server) handleUpdateProfile(w http.ResponseWriter, r *http.Request, id string) {
	existing, err := s.st.GetProfile(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "profile_not_found", "profile not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load profile")
		return
	}
	var in profileInput
	if err := decodeBody(r, &in, s.cfg.Limits.MaxRequestBytes); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if in.Revision < 1 {
		writeError(w, 400, "invalid_request", "revision is required for profile updates")
		return
	}
	p, verr := s.validateProfileInput(in, &existing)
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	p.ID = id
	if err := s.st.UpdateProfile(&p); err != nil {
		switch {
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "profile revision is stale")
		case errors.Is(err, store.ErrArchived):
			writeError(w, 409, "profile_archived", "profile is archived")
		case errors.Is(err, store.ErrSlugConflict):
			writeError(w, 409, "slug_conflict", "profile slug already exists")
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "profile_not_found", "profile not found")
		default:
			writeError(w, 500, "internal_error", "failed to update profile")
		}
		return
	}
	writeJSON(w, 200, p)
}

func parseOptionalRevision(r *http.Request) (*int, error) {
	if q := strings.TrimSpace(r.URL.Query().Get("revision")); q != "" {
		n, err := strconv.Atoi(q)
		if err != nil || n < 1 {
			return nil, fmt.Errorf("invalid revision")
		}
		return &n, nil
	}
	var body struct {
		Revision *int `json:"revision"`
	}
	if err := decodeBody(r, &body, 4096); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			return nil, err
		}
		if errors.Is(err, io.EOF) {
			return nil, nil
		}
		return nil, err
	}
	if body.Revision != nil && *body.Revision < 1 {
		return nil, fmt.Errorf("invalid revision")
	}
	return body.Revision, nil
}

func (s *Server) handleArchiveProfile(w http.ResponseWriter, r *http.Request, id string) {
	rev, err := parseOptionalRevision(r)
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid revision")
		return
	}
	p, err := s.st.ArchiveProfile(id, rev)
	if err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "profile_not_found", "profile not found")
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "profile revision is stale")
		default:
			writeError(w, 500, "internal_error", "failed to archive profile")
		}
		return
	}
	writeJSON(w, 200, p)
}
