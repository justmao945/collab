package api

import (
	"errors"
	"net/http"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
	"collab/node/internal/tools"
)

func (s *Node) handleListProjects(w http.ResponseWriter, r *http.Request) {
	out := make([]model.ProjectDetail, 0)
	for _, p := range s.st.Projects() {
		active, err := s.st.CountActiveWorkers(p.ID)
		if err != nil {
			writeError(w, 500, "internal_error", "failed to load projects")
			return
		}
		out = append(out, model.ProjectDetail{ID: p.ID, Name: p.Name(), Root: p.Root, ActiveWorkers: active})
	}
	writeJSON(w, 200, map[string]any{"projects": out})
}

type agentInfo struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description"`
	Tier        string `json:"tier"`
	Executor    string `json:"executor"`
	Provider    string `json:"provider"`
	ModelAlias  string `json:"modelAlias"`
	ModelName   string `json:"modelName"`
	ModelID     string `json:"modelId"`
	Effort      string `json:"effort"`
	Role        string `json:"role"`
	Revision    int    `json:"revision"`
	Configured  bool   `json:"configured"`
}

func (s *Node) agentConfigured(agent config.AgentDef, providers map[string]bool, ompAvailable bool) bool {
	if agent.Executor == "omp" {
		return ompAvailable
	}
	return providers[agent.Provider]
}

func (s *Node) agentCatalogStatus() (map[string]bool, bool) {
	providers := s.st.ProviderConfigured()
	_, ompErr := config.ResolveOmpBinary(s.settings.Omp)
	return providers, ompErr == nil
}

func (s *Node) handleListAgents(w http.ResponseWriter, r *http.Request) {
	providers, ompAvailable := s.agentCatalogStatus()
	agents := s.resolvedAgents()
	out := make([]agentInfo, 0, len(agents))
	for _, a := range agents {
		out = append(out, agentInfo{
			ID: a.ID, Name: a.Name, Description: a.IntendedUse, Tier: a.Tier, Executor: a.Executor,
			Provider: a.Provider, ModelAlias: a.ModelAlias, ModelName: a.ModelName, ModelID: a.ModelID,
			Effort: a.Effort, Role: a.Role, Revision: a.Revision,
			Configured: s.agentConfigured(a, providers, ompAvailable),
		})
	}
	writeJSON(w, 200, map[string]any{"agents": out})
}

type agentToolInfo struct {
	Name        string `json:"name"`
	Description string `json:"description"`
}

type agentDetail struct {
	ID                      string          `json:"id"`
	Name                    string          `json:"name"`
	Description             string          `json:"description"`
	Tier                    string          `json:"tier"`
	Executor                string          `json:"executor"`
	Provider                string          `json:"provider"`
	ModelAlias              string          `json:"modelAlias"`
	ModelName               string          `json:"modelName"`
	ModelID                 string          `json:"modelId"`
	Effort                  string          `json:"effort"`
	Role                    string          `json:"role"`
	Revision                int             `json:"revision"`
	Configured              bool            `json:"configured"`
	ContextWindow           int             `json:"contextWindow,omitempty"`
	ContextThresholdPercent int             `json:"contextThresholdPercent,omitempty"`
	Prompt                  string          `json:"prompt"`
	Tools                   []agentToolInfo `json:"tools"`
}

func (s *Node) handleGetAgent(w http.ResponseWriter, r *http.Request, id string) {
	agent, ok := config.FindAgent(s.resolvedAgents(), id)
	if !ok {
		writeError(w, 404, "agent_not_found", "agent not found")
		return
	}
	providers, ompAvailable := s.agentCatalogStatus()
	var contextWindow, threshold int
	toolInfos := []agentToolInfo{}
	if agent.Executor == "omp" {
		contextWindow = agent.ContextWindow
	} else {
		spec, ok := provider.Lookup(agent.Provider, agent.ModelID)
		if !ok {
			writeError(w, 500, "internal_error", "built-in agent model is not supported")
			return
		}
		defs := tools.Definitions()
		toolInfos = make([]agentToolInfo, 0, len(defs))
		for _, def := range defs {
			toolInfos = append(toolInfos, agentToolInfo{
				Name: def.Function.Name, Description: def.Function.Description,
			})
		}
		contextWindow = spec.ContextWindow
		threshold = config.ContextCompactionPercent
	}
	writeJSON(w, 200, agentDetail{
		ID: agent.ID, Name: agent.Name, Description: agent.IntendedUse, Tier: agent.Tier,
		Executor: agent.Executor, Provider: agent.Provider,
		ModelAlias: agent.ModelAlias, ModelName: agent.ModelName, ModelID: agent.ModelID,
		Effort: agent.Effort, Role: agent.Role, Revision: agent.Revision,
		Configured:    s.agentConfigured(agent, providers, ompAvailable),
		ContextWindow: contextWindow, ContextThresholdPercent: threshold,
		Prompt: agent.Prompt, Tools: toolInfos,
	})
}

type providerStatus struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Configured bool   `json:"configured"`
}

func (s *Node) handleListProviders(w http.ResponseWriter, r *http.Request) {
	configured := s.st.ProviderConfigured()
	out := make([]providerStatus, 0)
	for _, p := range provider.Providers() {
		out = append(out, providerStatus{ID: p.ID, Name: p.Name, Configured: configured[p.ID]})
	}
	_, ompErr := config.ResolveOmpBinary(s.settings.Omp)
	out = append(out, providerStatus{ID: "omp", Name: "omp", Configured: ompErr == nil})
	writeJSON(w, 200, map[string]any{"providers": out})
}

func (s *Node) handleProjectRead(w http.ResponseWriter, r *http.Request) {
	var req readRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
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
