package api

import (
	"context"
	"strings"
	"sync"
	"time"

	"collab/node/internal/agent"
	"collab/node/internal/config"
)

const (
	ompRoleCacheTTL       = 60 * time.Second
	ompRoleResolveTimeout = 5 * time.Second
)

// ompRoleCache lazily resolves omp selectors and caches the result (including
// a failed attempt) for one TTL so GET /v1/agents never launches omp on every
// request.
type ompRoleCache struct {
	mu       sync.Mutex
	resolver agent.OmpRoleResolver
	ttl      time.Duration
	timeout  time.Duration
	now      func() time.Time

	key     string
	models  map[string]agent.OmpModelInfo
	expires time.Time
	loaded  bool
	failed  bool
}

func newOmpRoleCache(resolver agent.OmpRoleResolver, ttl, timeout time.Duration) *ompRoleCache {
	if ttl <= 0 {
		ttl = ompRoleCacheTTL
	}
	if timeout <= 0 {
		timeout = ompRoleResolveTimeout
	}
	return &ompRoleCache{resolver: resolver, ttl: ttl, timeout: timeout, now: time.Now}
}

func (c *ompRoleCache) resolve(selectors []string) (map[string]agent.OmpModelInfo, error) {
	if c == nil || c.resolver == nil || len(selectors) == 0 {
		return nil, nil
	}
	key := strings.Join(selectors, "\x00")
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.loaded && c.key == key && c.now().Before(c.expires) {
		if c.failed {
			return nil, nil
		}
		return c.models, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), c.timeout)
	defer cancel()
	models, err := c.resolver.ResolveModels(ctx, selectors)
	c.key = key
	c.loaded = true
	c.expires = c.now().Add(c.ttl)
	if err != nil {
		c.failed = true
		c.models = nil
		return nil, err
	}
	c.failed = false
	c.models = models
	return models, nil
}

func ompAgentSelector(def config.AgentDef) string {
	if def.Executor != "omp" {
		return ""
	}
	if modelID := strings.TrimSpace(def.ModelID); modelID != "" {
		return modelID
	}
	if role := config.OmpRoleForProfileID(def.ID); role != "" {
		return "@" + role
	}
	return ""
}

func applyOmpModel(def config.AgentDef, info agent.OmpModelInfo) config.AgentDef {
	explicit := strings.TrimSpace(def.ModelID) != ""
	provider := strings.TrimSpace(info.Provider)
	modelID := strings.TrimSpace(info.ModelID)
	modelName := strings.TrimSpace(info.ModelName)
	effort := strings.TrimSpace(info.Effort)
	if provider != "" {
		def.Provider = provider
	}
	if explicit {
		if modelName != "" {
			def.ModelName = modelName
		}
	} else {
		if modelID != "" {
			def.ModelID = modelID
			def.ModelResolved = true
		}
		if modelName != "" {
			def.ModelName = modelName
		}
	}
	if strings.TrimSpace(def.Effort) == "" && effort != "" {
		def.Effort = effort
	}
	if info.ContextWindow > 0 {
		def.ContextWindow = info.ContextWindow
	}
	return def
}

func (s *Node) resolvedAgents() []config.AgentDef {
	agents := config.ResolveAgents(s.settings.Agents, s.settings.Omp)
	if s.ompRoles == nil {
		return agents
	}
	selectors := make([]string, 0, len(agents))
	seen := make(map[string]bool, len(agents))
	for _, def := range agents {
		selector := ompAgentSelector(def)
		if selector != "" && !seen[selector] {
			seen[selector] = true
			selectors = append(selectors, selector)
		}
	}
	models, err := s.ompRoles.resolve(selectors)
	if err != nil {
		s.log("warning", "omp", "omp role resolution failed; using fallback: "+err.Error())
	}
	if len(models) == 0 {
		return agents
	}
	for i := range agents {
		if agents[i].Executor != "omp" {
			continue
		}
		selector := ompAgentSelector(agents[i])
		if info, ok := models[selector]; ok {
			agents[i] = applyOmpModel(agents[i], info)
		}
	}
	return agents
}
