package mcp

import (
	"context"
	"encoding/json"
)

// transport is one live MCP server connection. Calls may run concurrently up
// to the manager's per-server/global caps; each transport correlates responses
// by JSON-RPC id.
type transport interface {
	Call(ctx context.Context, method string, params any) (json.RawMessage, error)
	Notify(ctx context.Context, method string, params any) error
	Close()
	Healthy() bool
}

type protocolVersionSetter interface {
	SetProtocolVersion(string)
}
