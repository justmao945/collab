// Package tools implements the fixed native coding toolset used by Collab
// Workers. File tools are root-contained with os.Root; bash runs as the server
// OS user and is deliberately not a sandbox.
package tools

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"time"

	"collab/server/internal/provider"
)

// Limits bounds tool input, traversal, output, and command lifetime.
type Limits struct {
	MaxReadBytes        int64
	MaxReadLines        int
	MaxReadFileBytes    int64
	MaxDirectoryEntries int
	MaxWriteBytes       int
	MaxPatternBytes     int
	MaxGrepMatches      int
	MaxGlobResults      int
	MaxLineBytes        int
	MaxCommandBytes     int
	MaxBashOutputBytes  int
	CommandTimeout      time.Duration
	AbortGrace          time.Duration
}

// DefaultLimits returns conservative standalone defaults. The agent overrides
// the configurable read and timeout values from server settings.
func DefaultLimits() Limits {
	return Limits{
		MaxReadBytes:        256 << 10,
		MaxReadLines:        2000,
		MaxReadFileBytes:    4 << 20,
		MaxDirectoryEntries: 1000,
		MaxWriteBytes:       1 << 20,
		MaxPatternBytes:     1024,
		MaxGrepMatches:      200,
		MaxGlobResults:      1000,
		MaxLineBytes:        2048,
		MaxCommandBytes:     16 << 10,
		MaxBashOutputBytes:  64 << 10,
		CommandTimeout:      120 * time.Second,
		AbortGrace:          5 * time.Second,
	}
}

// Registry is one Worker's workspace-scoped tool dispatcher.
type Registry struct {
	root     *os.Root
	rootPath string
	limits   Limits
}

// New opens the project root for the lifetime of a Worker run.
func New(rootPath string, limits Limits) (*Registry, error) {
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return nil, fmt.Errorf("open project root: %w", err)
	}
	return &Registry{root: root, rootPath: rootPath, limits: limits}, nil
}

// Close releases the project root handle.
func (r *Registry) Close() error { return r.root.Close() }

// Outcome is one tool result. Content is sent to the model; effects are
// committed to public Worker state only when the call succeeded.
type Outcome struct {
	Content      string
	ChangedPaths []string
	TestEvidence []string
}

type toolFailure struct {
	OK    bool   `json:"ok"`
	Error string `json:"error"`
}

func failure(err error) Outcome {
	msg := "tool call failed"
	if err != nil {
		msg = err.Error()
	}
	if len(msg) > 4000 {
		msg = msg[:4000] + "…"
	}
	raw, _ := json.Marshal(toolFailure{OK: false, Error: msg})
	return Outcome{Content: string(raw)}
}

func success(fields map[string]any, effects Outcome) Outcome {
	fields["ok"] = true
	raw, err := json.Marshal(fields)
	if err != nil {
		return failure(errors.New("encode tool output"))
	}
	effects.Content = string(raw)
	return effects
}

func decodeArgs(raw json.RawMessage, dst any) error {
	if len(bytes.TrimSpace(raw)) == 0 || string(bytes.TrimSpace(raw)) == "null" {
		raw = []byte("{}")
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return fmt.Errorf("invalid arguments: %w", err)
	}
	var extra any
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("invalid arguments: trailing JSON data")
		}
		return fmt.Errorf("invalid arguments: %w", err)
	}
	return nil
}

func (r *Registry) hasContext(ctx context.Context) error {
	if ctx == nil {
		return nil
	}
	return ctx.Err()
}

// Definitions returns the stable function schemas for every native tool.
func Definitions() []provider.Tool {
	return []provider.Tool{
		toolDef("read", "Read a UTF-8 text file inside the project root. offset is a 1-based line number; output is bounded by line, byte, and file-size limits.", map[string]any{
			"path":   map[string]any{"type": "string", "description": "Project-relative file path."},
			"offset": map[string]any{"type": "integer", "minimum": 1, "description": "Optional 1-based first line."},
			"limit":  map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum lines."},
		}, []string{"path"}),
		toolDef("list", "List a project directory (default: project root), sorted by name.", map[string]any{
			"path": map[string]any{"type": "string", "description": "Optional project-relative directory."},
		}, nil),
		toolDef("glob", "Find project files/directories matching a relative glob pattern. '**' matches zero or more path segments.", map[string]any{
			"pattern": map[string]any{"type": "string", "description": "Project-relative glob pattern."},
			"limit":   map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum results."},
		}, []string{"pattern"}),
		toolDef("grep", "Search project text files with a Go regular expression. Returns bounded matching lines.", map[string]any{
			"pattern": map[string]any{"type": "string", "description": "Go (RE2) regular expression."},
			"path":    map[string]any{"type": "string", "description": "Optional project-relative file or directory."},
			"glob":    map[string]any{"type": "string", "description": "Optional glob filter for searched files."},
			"limit":   map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum matches."},
		}, []string{"pattern"}),
		toolDef("edit", "Replace an exact string in a UTF-8 project file. old_string must be unique unless replace_all is true. Writes are atomic.", map[string]any{
			"path":        map[string]any{"type": "string"},
			"old_string":  map[string]any{"type": "string"},
			"new_string":  map[string]any{"type": "string"},
			"replace_all": map[string]any{"type": "boolean"},
		}, []string{"path", "old_string", "new_string"}),
		toolDef("write", "Create or replace a UTF-8 project file atomically.", map[string]any{
			"path":    map[string]any{"type": "string"},
			"content": map[string]any{"type": "string"},
		}, []string{"path", "content"}),
		toolDef("bash", "Run a shell command as the server OS user with cwd at the project root (or a relative cwd). The shell is NOT sandboxed: it can access the network and host files. Bounded timeout and process-group cancellation apply, but descendants that create a new session/process group (setsid) may survive timeout/abort. Output waits are bounded.", map[string]any{
			"command":    map[string]any{"type": "string"},
			"cwd":        map[string]any{"type": "string", "description": "Optional project-relative working directory."},
			"timeout_ms": map[string]any{"type": "integer", "minimum": 1, "description": "Optional timeout; capped by the server."},
		}, []string{"command"}),
	}
}

func toolDef(name, description string, properties map[string]any, required []string) provider.Tool {
	params := map[string]any{"type": "object", "properties": properties}
	if len(required) > 0 {
		params["required"] = required
	}
	return provider.Tool{
		Type: "function",
		Function: provider.ToolFunction{
			Name:        name,
			Description: description,
			Parameters:  params,
		},
	}
}

// Run dispatches one model tool call. Errors are returned as model-visible
// tool failures rather than terminating the Worker loop.
func (r *Registry) Run(ctx context.Context, name string, rawArgs json.RawMessage) (out Outcome) {
	defer func() {
		if recovered := recover(); recovered != nil {
			out = failure(fmt.Errorf("tool failed unexpectedly: %v", recovered))
		}
	}()
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	switch name {
	case "read":
		out = r.runRead(ctx, rawArgs)
	case "list":
		out = r.runList(ctx, rawArgs)
	case "glob":
		out = r.runGlob(ctx, rawArgs)
	case "grep":
		out = r.runGrep(ctx, rawArgs)
	case "edit":
		out = r.runEdit(ctx, rawArgs)
	case "write":
		out = r.runWrite(ctx, rawArgs)
	case "bash":
		out = r.runBash(ctx, rawArgs)
	default:
		return failure(fmt.Errorf("unknown tool %q", name))
	}
	return out
}
