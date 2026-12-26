package api

import (
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/store"
)

func nodeModelFromConfig(m config.ModelConfig) model.NodeModel {
	efforts := m.Efforts
	if efforts == nil {
		efforts = []string{}
	}
	return model.NodeModel{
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

func (s *Node) configModels() ([]model.NodeModel, error) {
	models, err := s.st.ListModels()
	if err != nil {
		return nil, err
	}
	out := make([]model.NodeModel, 0, len(models))
	for _, m := range models {
		out = append(out, nodeModelFromConfig(m))
	}
	return out, nil
}

func (s *Node) configProjectDetails() ([]model.ProjectDetail, error) {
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

func (s *Node) configProjectDetail(id string) (model.ProjectDetail, error) {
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

func (s *Node) handleListProjects(w http.ResponseWriter, r *http.Request) {
	projects, err := s.configProjectDetails()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load projects")
		return
	}
	writeJSON(w, 200, map[string]any{"projects": projects})
}

func (s *Node) handleGetProject(w http.ResponseWriter, r *http.Request, id string) {
	detail, err := s.configProjectDetail(id)
	if err != nil {
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, 404, "project_not_found", "project not found")
			return
		}
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	writeJSON(w, 200, detail)
}

type projectInput struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Root       string `json:"root"`
	MaxWorkers int    `json:"maxWorkers"`
	Revision   int    `json:"revision"`
}

func (s *Node) validateProjectInput(in projectInput, id string) (config.ProjectConfig, *requestError) {
	p := config.ProjectConfig{
		ID: id, Name: in.Name, Root: in.Root, MaxWorkers: in.MaxWorkers, Revision: in.Revision,
	}
	if err := config.ValidateProject(&p, s.limits()); err != nil {
		return p, &requestError{400, "invalid_project", err.Error()}
	}
	return p, nil
}

func (s *Node) handleCreateProject(w http.ResponseWriter, r *http.Request) {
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

func (s *Node) handleUpdateProject(w http.ResponseWriter, r *http.Request, id string) {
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
	detail, err := s.configProjectDetail(id)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	writeJSON(w, 200, detail)
}

func (s *Node) handleDeleteProject(w http.ResponseWriter, r *http.Request, id string) {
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

func (s *Node) handleListModels(w http.ResponseWriter, r *http.Request) {
	models, err := s.configModels()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load models")
		return
	}
	writeJSON(w, 200, map[string]any{"models": models})
}

func (s *Node) handleGetModel(w http.ResponseWriter, r *http.Request, alias string) {
	m, err := s.st.GetModel(alias)
	if err != nil {
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, 404, "model_not_found", "model not found")
			return
		}
		writeError(w, 500, "internal_error", "failed to load model")
		return
	}
	writeJSON(w, 200, nodeModelFromConfig(m))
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

func (s *Node) handleCreateModel(w http.ResponseWriter, r *http.Request) {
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
	writeJSON(w, 201, nodeModelFromConfig(m))
}

func (s *Node) handleUpdateModel(w http.ResponseWriter, r *http.Request, alias string) {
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
	writeJSON(w, 200, nodeModelFromConfig(m))
}

func (s *Node) handleDeleteModel(w http.ResponseWriter, r *http.Request, alias string) {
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

func (s *Node) configSettingsPayload() (map[string]any, error) {
	settings := s.currentSettings()
	projects, err := s.configProjectDetails()
	if err != nil {
		return nil, err
	}
	models, err := s.configModels()
	if err != nil {
		return nil, err
	}
	epoch, headSeq, _, err := s.st.Meta()
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"nodeName":     settings.Name,
		"version":      Version,
		"listen":       s.runtime.DeviceListen,
		"publicOrigin": settings.PublicOrigin,
		"dataDir":      s.runtime.DataDir,
		"startedAt":    s.started.Format(time.RFC3339),
		"epoch":        epoch,
		"headSeq":      headSeq,
		"revision":     settings.Revision,
		"projects":     projects,
		"models":       models,
		"limits":       settings.Limits,
	}, nil
}

func (s *Node) handleGetNode(w http.ResponseWriter, r *http.Request) {
	payload, err := s.configSettingsPayload()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	writeJSON(w, 200, payload)
}

type settingsInput struct {
	NodeName     string               `json:"nodeName"`
	PublicOrigin string               `json:"publicOrigin"`
	Limits       *config.LimitsConfig `json:"limits"`
	Revision     int                  `json:"revision"`
}

func (s *Node) handleUpdateNode(w http.ResponseWriter, r *http.Request) {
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
	candidate.Name = in.NodeName
	candidate.PublicOrigin = in.PublicOrigin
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
	payload, err := s.configSettingsPayload()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	writeJSON(w, 200, payload)
}

func (s *Node) handleListDevices(w http.ResponseWriter, r *http.Request) {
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

func (s *Node) handleRevokeDevice(w http.ResponseWriter, r *http.Request, id string) {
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

func (s *Node) handleDisconnectDevice(w http.ResponseWriter, r *http.Request, id string) {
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

func (s *Node) handleLogs(w http.ResponseWriter, r *http.Request) {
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
