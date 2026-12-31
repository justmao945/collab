package agent

import (
	"context"
	"encoding/json"

	"collab/node/internal/provider"
	"collab/node/internal/tools"
)

func (a *workerRuntime) runMCPTool(ctx context.Context, setup *workerSetup, call provider.ToolCall, raw json.RawMessage) tools.Outcome {
	binding, ok := setup.mcpTools[call.Function.Name]
	if !ok {
		return tools.Outcome{Content: "MCP tool is not available"}
	}
	manager := a.sup.getMCPManager()
	if manager == nil {
		return tools.Outcome{Content: "MCP tool is not available"}
	}
	result := manager.CallTool(ctx, binding.ServerID, binding.RawName, raw)
	return tools.Outcome{Content: result.Content}
}
