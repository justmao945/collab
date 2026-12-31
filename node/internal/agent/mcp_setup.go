package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"

	"collab/node/internal/config"
	"collab/node/internal/mcp"
	"collab/node/internal/model"
	"collab/node/internal/provider"
)

var errMCPChanged = errors.New("MCP configuration or tools changed while the worker was running; start a new worker")

type mcpBinding struct {
	ServerID string
	RawName  string
}

type mcpHashEntry struct {
	Name        string         `json:"name"`
	ServerID    string         `json:"serverId"`
	RawName     string         `json:"rawName"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

func nativeMCPAllowlist(agents *config.AgentsConfig, profileID string) []string {
	switch profileID {
	case "small", "good", "slow":
		return config.BuiltinTierMCP(agents, profileID)
	default:
		return nil
	}
}

func hashMCPCatalog(catalog mcp.Catalog) string {
	entries := make([]mcpHashEntry, 0)
	for _, srv := range catalog.Servers {
		for _, tool := range srv.Tools {
			entries = append(entries, mcpHashEntry{
				Name:        mcp.ToolName(srv.ID, tool.Name),
				ServerID:    srv.ID,
				RawName:     tool.Name,
				Description: tool.Description,
				InputSchema: tool.InputSchema,
			})
		}
	}
	raw, _ := json.Marshal(entries)
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

func installMCPCatalog(setup *workerSetup, catalog mcp.Catalog) error {
	existing := make(map[string]bool, len(setup.toolDefs))
	for _, def := range setup.toolDefs {
		existing[def.Function.Name] = true
	}
	bindings := make(map[string]mcpBinding)
	defs := make([]provider.Tool, 0)
	total := 0
	for _, srv := range catalog.Servers {
		for _, tool := range srv.Tools {
			total++
			if total > mcp.MaxWorkerMCPTools {
				return fmt.Errorf("MCP tool count exceeds the per-worker limit of %d", mcp.MaxWorkerMCPTools)
			}
			name := mcp.ToolName(srv.ID, tool.Name)
			if existing[name] {
				return fmt.Errorf("MCP tool name collision: %s", name)
			}
			existing[name] = true
			bindings[name] = mcpBinding{ServerID: srv.ID, RawName: tool.Name}
			schema := tool.InputSchema
			if schema == nil {
				schema = map[string]any{}
			}
			defs = append(defs, provider.Tool{
				Type: "function",
				Function: provider.ToolFunction{
					Name:        name,
					Description: tool.Description,
					Parameters:  schema,
				},
			})
		}
	}
	setup.mcpTools = bindings
	setup.toolDefs = append(setup.toolDefs, defs...)
	return nil
}

// prepareWorkerMCP connects allowlisted servers on a fresh start or reconciles
// the persisted config/tool digest on resume. It runs before StartWorker and
// before any provider request.
func (a *workerRuntime) prepareWorkerMCP(ctx context.Context, setup *workerSetup, resume bool, persisted *model.MCPSnapshot) (*model.MCPSnapshot, error) {
	agentsCfg := a.sup.settings().Agents
	if agentsCfg == nil {
		agentsCfg = a.sup.st.Config().Agents
	}
	allow := nativeMCPAllowlist(agentsCfg, a.rec.ProfileID)
	if len(allow) == 0 {
		if resume && persisted != nil {
			return nil, errMCPChanged
		}
		setup.mcpTools = nil
		return nil, nil
	}
	manager := a.sup.getMCPManager()
	if manager == nil {
		return nil, &mcp.ServerError{ID: allow[0], Phase: mcp.PhaseConnect}
	}
	catalog, err := manager.Ensure(ctx, allow)
	if err != nil {
		return nil, err
	}
	snapshot := &model.MCPSnapshot{ConfigHash: catalog.ConfigHash, ToolsHash: hashMCPCatalog(catalog)}
	if resume {
		if persisted == nil || persisted.ConfigHash != snapshot.ConfigHash || persisted.ToolsHash != snapshot.ToolsHash {
			return nil, errMCPChanged
		}
	}
	if err := installMCPCatalog(setup, catalog); err != nil {
		return nil, err
	}
	if resume {
		return nil, nil
	}
	return snapshot, nil
}
