package api

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/idgen"
	"collab/server/internal/model"
	"collab/server/internal/store"
)

func (s *Server) routeAdmin(w http.ResponseWriter, r *http.Request) {
	if !s.adminHeaderOK(r) {
		writeError(w, 403, "forbidden", "missing X-Collab-Admin header")
		return
	}
	path := r.URL.Path
	switch path {
	case "/admin/api/overview":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminOverview(w, r)
	case "/admin/api/projects":
		switch r.Method {
		case "GET":
			s.handleAdminProjects(w, r)
		case "POST":
			s.handleAdminCreateProject(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/models":
		switch r.Method {
		case "GET":
			s.handleAdminModels(w, r)
		case "POST":
			s.handleAdminCreateModel(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/pairing":
		switch r.Method {
		case "GET":
			s.handleAdminPairingList(w, r)
		case "POST":
			s.handleAdminPairingCreate(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/devices":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminDevices(w, r)
	case "/admin/api/workers":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListWorkers(w, r)
	case "/admin/api/profiles":
		switch r.Method {
		case "GET":
			s.handleListProfiles(w, r)
		case "POST":
			s.handleCreateProfile(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/settings":
		switch r.Method {
		case "GET":
			s.handleAdminSettings(w, r)
		case "PUT":
			s.handleAdminUpdateSettings(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/logs":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminLogs(w, r)
	default:
		switch {
		case strings.HasPrefix(path, "/admin/api/projects/"):
			id := strings.TrimPrefix(path, "/admin/api/projects/")
			if id == "" || strings.Contains(id, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "PUT":
				s.handleAdminUpdateProject(w, r, id)
			case "DELETE":
				s.handleAdminDeleteProject(w, r, id)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		case strings.HasPrefix(path, "/admin/api/models/"):
			alias := strings.TrimPrefix(path, "/admin/api/models/")
			if alias == "" || strings.Contains(alias, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "PUT":
				s.handleAdminUpdateModel(w, r, alias)
			case "DELETE":
				s.handleAdminDeleteModel(w, r, alias)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		case strings.HasPrefix(path, "/admin/api/pairing/"):
			rest := strings.TrimPrefix(path, "/admin/api/pairing/")
			code := strings.TrimSuffix(rest, "/revoke")
			if code == "" || strings.Contains(code, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if r.Method != "DELETE" && !(r.Method == "POST" && strings.HasSuffix(rest, "/revoke")) {
				writeError(w, 405, "method_not_allowed", "method not allowed")
				return
			}
			if !s.pairing.Revoke(code) {
				writeError(w, 404, "pairing_code_not_found", "pairing code not found")
				return
			}
			s.log("info", "pairing", "pairing code revoked")
			writeJSON(w, 200, map[string]any{"revoked": true})
		case strings.HasPrefix(path, "/admin/api/devices/"):
			rest := strings.TrimPrefix(path, "/admin/api/devices/")
			parts := strings.Split(rest, "/")
			if len(parts) != 2 || parts[0] == "" || r.Method != "POST" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch parts[1] {
			case "revoke":
				s.handleAdminRevokeDevice(w, r, parts[0])
			case "disconnect":
				s.handleAdminDisconnectDevice(w, r, parts[0])
			default:
				writeError(w, 404, "not_found", "not found")
			}
		case strings.HasPrefix(path, "/admin/api/workers/"):
			rest := strings.TrimPrefix(path, "/admin/api/workers/")
			parts := strings.Split(rest, "/")
			if parts[0] == "" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if len(parts) == 1 {
				if r.Method != "GET" {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				s.handleAdminWorkerDetail(w, r, parts[0])
				return
			}
			if len(parts) == 2 && r.Method == "POST" {
				switch parts[1] {
				case "steer":
					s.handleAdminSteer(w, r, parts[0])
				case "abort":
					s.handleAdminAbort(w, r, parts[0])
				default:
					writeError(w, 404, "not_found", "not found")
				}
				return
			}
			writeError(w, 404, "not_found", "not found")
		case strings.HasPrefix(path, "/admin/api/profiles/"):
			id := strings.TrimPrefix(path, "/admin/api/profiles/")
			if id == "" || strings.Contains(id, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "PUT":
				s.handleUpdateProfile(w, r, id)
			case "DELETE":
				s.handleArchiveProfile(w, r, id)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		default:
			writeError(w, 404, "not_found", "not found")
		}
	}
}

func adminModelFromConfig(m config.ModelConfig) model.AdminModel {
	efforts := m.Efforts
	if efforts == nil {
		efforts = []string{}
	}
	return model.AdminModel{
		CatalogModel: model.CatalogModel{
			Alias: m.Alias, Name: m.Name, Provider: m.Provider, ModelID: m.ModelID,
			Efforts: append([]string(nil), efforts...), DefaultEffort: m.DefaultEffort,
		},
		Revision: m.Revision,
	}
}

func projectDetailFromConfig(p config.ProjectConfig, activeWorkers int) model.ProjectDetail {
	return model.ProjectDetail{
		ID: p.ID, Name: p.Name, Root: p.Root,
		MaxWorkers: p.MaxWorkers, ActiveWorkers: activeWorkers, Revision: p.Revision,
	}
}

func (s *Server) adminModels() ([]model.AdminModel, error) {
	models, err := s.st.ListModels()
	if err != nil {
		return nil, err
	}
	out := make([]model.AdminModel, 0, len(models))
	for _, m := range models {
		out = append(out, adminModelFromConfig(m))
	}
	return out, nil
}

func (s *Server) adminProjectDetails() ([]model.ProjectDetail, error) {
	projects, err := s.st.ListProjects()
	if err != nil {
		return nil, err
	}
	out := make([]model.ProjectDetail, 0, len(projects))
	for _, p := range projects {
		active, err := s.st.CountActiveWorkers(p.ID)
		if err != nil {
			return nil, err
		}
		out = append(out, projectDetailFromConfig(p, active))
	}
	return out, nil
}

func (s *Server) adminProjectDetail(id string) (model.ProjectDetail, error) {
	p, err := s.st.GetProject(id)
	if err != nil {
		return model.ProjectDetail{}, err
	}
	active, err := s.st.CountActiveWorkers(id)
	if err != nil {
		return model.ProjectDetail{}, err
	}
	return projectDetailFromConfig(p, active), nil
}

func (s *Server) handleAdminOverview(w http.ResponseWriter, r *http.Request) {
	settings := s.currentSettings()
	profiles, err := s.st.ListProfiles()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	workers, err := s.st.ListWorkers()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	devices, err := s.st.ListDevices()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	projects, err := s.st.ListProjects()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	models, err := s.st.ListModels()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	epoch, headSeq, oldestSeq, err := s.st.Meta()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	byStatus := map[string]int{}
	for _, wk := range workers {
		byStatus[wk.Status]++
	}
	activeProfiles := 0
	for _, p := range profiles {
		if !p.Archived {
			activeProfiles++
		}
	}
	activeDevices := 0
	connectedDevices := 0
	for _, d := range devices {
		if d.RevokedAt == "" {
			activeDevices++
			if s.hub.Connected(d.ID) {
				connectedDevices++
			}
		}
	}
	writeJSON(w, 200, map[string]any{
		"serverName":       settings.Name,
		"version":          Version,
		"startedAt":        s.started.Format(time.RFC3339),
		"projects":         len(projects),
		"models":           len(models),
		"profiles":         activeProfiles,
		"archivedProfiles": len(profiles) - activeProfiles,
		"workers":          len(workers),
		"workersByStatus":  byStatus,
		"devices":          len(devices),
		"activeDevices":    activeDevices,
		"connectedDevices": connectedDevices,
		"epoch":            epoch,
		"headSeq":          headSeq,
		"oldestSeq":        oldestSeq,
		"eventRetention":   settings.Limits.EventRetention,
	})
}

func (s *Server) handleAdminProjects(w http.ResponseWriter, r *http.Request) {
	projects, err := s.adminProjectDetails()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load projects")
		return
	}
	writeJSON(w, 200, map[string]any{"projects": projects})
}

type projectInput struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Root       string `json:"root"`
	MaxWorkers int    `json:"maxWorkers"`
	Revision   int    `json:"revision"`
}

func (s *Server) validateProjectInput(in projectInput, id string) (config.ProjectConfig, *requestError) {
	p := config.ProjectConfig{
		ID: id, Name: in.Name, Root: in.Root, MaxWorkers: in.MaxWorkers, Revision: in.Revision,
	}
	if err := config.ValidateProject(&p, s.limits()); err != nil {
		return p, &requestError{400, "invalid_project", err.Error()}
	}
	return p, nil
}

func (s *Server) handleAdminCreateProject(w http.ResponseWriter, r *http.Request) {
	var in projectInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	p, verr := s.validateProjectInput(in, strings.TrimSpace(in.ID))
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	if err := s.st.CreateProject(&p); err != nil {
		switch {
		case errors.Is(err, store.ErrExists):
			writeError(w, 409, "project_exists", "project id already exists")
		case errors.Is(err, store.ErrNameConflict):
			writeError(w, 409, "project_name_conflict", "project name already exists")
		default:
			writeError(w, 500, "internal_error", "failed to create project")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("project created: %s (%s)", p.ID, p.Name))
	writeJSON(w, 201, projectDetailFromConfig(p, 0))
}

func (s *Server) handleAdminUpdateProject(w http.ResponseWriter, r *http.Request, id string) {
	var in projectInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if in.ID != "" && strings.TrimSpace(in.ID) != id {
		writeError(w, 400, "invalid_request", "project id is immutable")
		return
	}
	if in.Revision < 1 {
		writeError(w, 400, "invalid_request", "revision is required for project updates")
		return
	}
	p, verr := s.validateProjectInput(in, id)
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	if err := s.st.UpdateProject(&p); err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "project_not_found", "project not found")
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "project revision is stale")
		case errors.Is(err, store.ErrNameConflict):
			writeError(w, 409, "project_name_conflict", "project name already exists")
		default:
			writeError(w, 500, "internal_error", "failed to update project")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("project updated: %s (%s)", p.ID, p.Name))
	detail, err := s.adminProjectDetail(id)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	writeJSON(w, 200, detail)
}

func (s *Server) handleAdminDeleteProject(w http.ResponseWriter, r *http.Request, id string) {
	rev, err := parseOptionalRevision(r)
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid revision")
		return
	}
	if err := s.st.DeleteProject(id, rev); err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "project_not_found", "project not found")
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "project revision is stale")
		case errors.Is(err, store.ErrInUse):
			writeError(w, 409, "project_in_use", "project is referenced by existing workers")
		default:
			writeError(w, 500, "internal_error", "failed to delete project")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("project deleted: %s", id))
	writeJSON(w, 200, map[string]any{"deleted": true, "id": id})
}

func (s *Server) handleAdminModels(w http.ResponseWriter, r *http.Request) {
	models, err := s.adminModels()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load models")
		return
	}
	writeJSON(w, 200, map[string]any{"models": models})
}

type modelInput struct {
	Alias         string   `json:"alias"`
	Name          string   `json:"name"`
	Provider      string   `json:"provider"`
	ModelID       string   `json:"modelId"`
	Efforts       []string `json:"efforts"`
	DefaultEffort string   `json:"defaultEffort"`
	Revision      int      `json:"revision"`
}

func validateModelInput(in modelInput, alias string) (config.ModelConfig, *requestError) {
	m := config.ModelConfig{
		Alias: alias, Name: in.Name, Provider: in.Provider, ModelID: in.ModelID,
		Efforts: append([]string(nil), in.Efforts...), DefaultEffort: in.DefaultEffort,
		Revision: in.Revision,
	}
	if err := config.ValidateModel(&m); err != nil {
		return m, &requestError{400, "invalid_model", err.Error()}
	}
	return m, nil
}

func (s *Server) handleAdminCreateModel(w http.ResponseWriter, r *http.Request) {
	var in modelInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	m, verr := validateModelInput(in, strings.TrimSpace(in.Alias))
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	if err := s.st.CreateModel(&m); err != nil {
		switch {
		case errors.Is(err, store.ErrExists):
			writeError(w, 409, "model_exists", "model alias already exists")
		default:
			writeError(w, 500, "internal_error", "failed to create model")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("model created: %s (%s)", m.Alias, m.Name))
	writeJSON(w, 201, adminModelFromConfig(m))
}

func (s *Server) handleAdminUpdateModel(w http.ResponseWriter, r *http.Request, alias string) {
	var in modelInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if in.Alias != "" && strings.TrimSpace(in.Alias) != alias {
		writeError(w, 400, "invalid_request", "model alias is immutable")
		return
	}
	if in.Revision < 1 {
		writeError(w, 400, "invalid_request", "revision is required for model updates")
		return
	}
	m, verr := validateModelInput(in, alias)
	if verr != nil {
		writeError(w, verr.Status, verr.Code, verr.Message)
		return
	}
	if err := s.st.UpdateModel(&m); err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "model_not_found", "model not found")
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "model revision is stale")
		default:
			writeError(w, 500, "internal_error", "failed to update model")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("model updated: %s (%s)", m.Alias, m.Name))
	writeJSON(w, 200, adminModelFromConfig(m))
}

func (s *Server) handleAdminDeleteModel(w http.ResponseWriter, r *http.Request, alias string) {
	rev, err := parseOptionalRevision(r)
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid revision")
		return
	}
	if err := s.st.DeleteModel(alias, rev); err != nil {
		switch {
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 404, "model_not_found", "model not found")
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "model revision is stale")
		case errors.Is(err, store.ErrInUse):
			writeError(w, 409, "model_in_use", "model is referenced by existing profiles or workers")
		default:
			writeError(w, 500, "internal_error", "failed to delete model")
		}
		return
	}
	s.log("info", "config", fmt.Sprintf("model deleted: %s", alias))
	writeJSON(w, 200, map[string]any{"deleted": true, "alias": alias})
}

func (s *Server) adminSettingsPayload() (map[string]any, error) {
	settings := s.currentSettings()
	projects, err := s.adminProjectDetails()
	if err != nil {
		return nil, err
	}
	models, err := s.adminModels()
	if err != nil {
		return nil, err
	}
	epoch, headSeq, _, err := s.st.Meta()
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"serverName":   settings.Name,
		"version":      Version,
		"listen":       s.runtime.DeviceListen,
		"adminListen":  s.runtime.AdminListen,
		"publicOrigin": settings.PublicOrigin,
		"dataDir":      s.runtime.DataDir,
		"ompPath":      settings.OMPPath,
		"startedAt":    s.started.Format(time.RFC3339),
		"epoch":        epoch,
		"headSeq":      headSeq,
		"revision":     settings.Revision,
		"projects":     projects,
		"models":       models,
		"limits":       settings.Limits,
	}, nil
}

func (s *Server) handleAdminSettings(w http.ResponseWriter, r *http.Request) {
	payload, err := s.adminSettingsPayload()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	writeJSON(w, 200, payload)
}

type settingsInput struct {
	ServerName   string               `json:"serverName"`
	PublicOrigin string               `json:"publicOrigin"`
	OMPPath      string               `json:"ompPath"`
	Limits       *config.LimitsConfig `json:"limits"`
	Revision     int                  `json:"revision"`
}

func (s *Server) handleAdminUpdateSettings(w http.ResponseWriter, r *http.Request) {
	var in settingsInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if in.Revision < 1 {
		writeError(w, 400, "invalid_request", "revision is required for settings updates")
		return
	}
	current := s.currentSettings()
	candidate := current
	candidate.Name = in.ServerName
	candidate.PublicOrigin = in.PublicOrigin
	candidate.OMPPath = in.OMPPath
	if in.Limits != nil {
		candidate.Limits = *in.Limits
	}
	candidate.Revision = in.Revision
	if err := config.ValidateSettings(&candidate); err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	projects, err := s.st.ListProjects()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load projects")
		return
	}
	for _, p := range projects {
		if p.MaxWorkers > candidate.Limits.MaxActiveWorkers {
			writeError(w, 400, "invalid_request", fmt.Sprintf("limits.maxActiveWorkers must be at least project %q maxWorkers (%d)", p.ID, p.MaxWorkers))
			return
		}
	}
	if err := s.st.UpdateSettings(&candidate); err != nil {
		switch {
		case errors.Is(err, store.ErrRevisionConflict):
			writeError(w, 409, "revision_conflict", "settings revision is stale")
		case errors.Is(err, store.ErrNotFound):
			writeError(w, 500, "internal_error", "settings not initialized")
		default:
			writeError(w, 500, "internal_error", "failed to update settings")
		}
		return
	}
	s.setSettings(candidate)
	s.st.ApplyLimits(candidate.Limits)
	s.pairing.SetTTL(candidate.Limits.PairingCodeTTL())
	s.log("info", "config", "settings updated")
	payload, err := s.adminSettingsPayload()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	writeJSON(w, 200, payload)
}

func (s *Server) pairingViews(settings config.Settings) ([]pairingView, error) {
	codes := s.pairing.List()
	out := make([]pairingView, 0, len(codes))
	for _, c := range codes {
		v, err := buildPairingView(c.Code, c.ExpiresAt, settings.PublicOrigin, settings.Name)
		if err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, nil
}

func (s *Server) handleAdminPairingList(w http.ResponseWriter, r *http.Request) {
	settings := s.currentSettings()
	views, err := s.pairingViews(settings)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to encode pairing QR")
		return
	}
	writeJSON(w, 200, map[string]any{
		"serverName": settings.Name,
		"origin":     settings.PublicOrigin,
		"codes":      views,
	})
}

func (s *Server) handleAdminPairingCreate(w http.ResponseWriter, r *http.Request) {
	code, ok := s.pairing.Create()
	if !ok {
		writeError(w, 409, "pairing_limit_reached", "too many active pairing codes")
		return
	}
	settings := s.currentSettings()
	view, err := buildPairingView(code.Code, code.ExpiresAt, settings.PublicOrigin, settings.Name)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to encode pairing QR")
		return
	}
	s.log("info", "pairing", "pairing code created")
	writeJSON(w, 201, view)
}

func (s *Server) handleAdminDevices(w http.ResponseWriter, r *http.Request) {
	devices, err := s.st.ListDevices()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to list devices")
		return
	}
	if devices == nil {
		devices = []model.Device{}
	}
	for i := range devices {
		devices[i].Connected = s.hub.Connected(devices[i].ID)
	}
	writeJSON(w, 200, map[string]any{"devices": devices})
}

func (s *Server) handleAdminRevokeDevice(w http.ResponseWriter, r *http.Request, id string) {
	dev, err := s.st.RevokeDevice(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "device_not_found", "device not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to revoke device")
		return
	}
	s.hub.DisconnectDevice(id)
	dev.Connected = false
	s.log("info", "device", "device revoked: "+id)
	writeJSON(w, 200, dev)
}

func (s *Server) handleAdminDisconnectDevice(w http.ResponseWriter, r *http.Request, id string) {
	dev, err := s.st.GetDevice(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "device_not_found", "device not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load device")
		return
	}
	n := s.hub.DisconnectDevice(id)
	dev.Connected = false
	s.log("info", "device", "device disconnected: "+id)
	writeJSON(w, 200, map[string]any{"device": dev, "disconnected": n})
}

func (s *Server) handleAdminWorkerDetail(w http.ResponseWriter, r *http.Request, id string) {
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
	steers, err := s.st.ListWorkerSteers(id)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker steers")
		return
	}
	writeJSON(w, 200, map[string]any{"worker": rec.Worker, "steers": steers})
}

func (s *Server) handleAdminSteer(w http.ResponseWriter, r *http.Request, id string) {
	var req struct {
		Message string `json:"message"`
	}
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if strings.TrimSpace(req.Message) == "" {
		writeError(w, 400, "invalid_request", "message is required")
		return
	}
	if int64(len(req.Message)) > s.limits().MaxMessageBytes {
		writeError(w, 413, "message_too_large", "message exceeds size limit")
		return
	}
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	worker, err := s.runnerFor(rec).Steer(context.Background(), idgen.RequestID(), req.Message)
	if err != nil {
		s.writeRunnerError(w, "steer", err)
		return
	}
	writeJSON(w, 200, worker)
}

func (s *Server) handleAdminAbort(w http.ResponseWriter, r *http.Request, id string) {
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	worker, err := s.runnerFor(rec).Abort(context.Background())
	if err != nil {
		s.writeRunnerError(w, "abort", err)
		return
	}
	writeJSON(w, 200, worker)
}

func (s *Server) handleAdminLogs(w http.ResponseWriter, r *http.Request) {
	limit := 200
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			writeError(w, 400, "invalid_request", "limit must be a positive integer")
			return
		}
		limit = n
	}
	if limit > 1000 {
		limit = 1000
	}
	logs, err := s.st.ListLogs(limit)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load logs")
		return
	}
	if logs == nil {
		logs = []model.LogEntry{}
	}
	writeJSON(w, 200, map[string]any{"logs": logs})
}
