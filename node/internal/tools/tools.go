// Package tools implements the fixed native coding toolset used by Collab
// Workers. File tools are root-contained with os.Root; bash runs as the node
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
	"sync"
	"sync/atomic"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/provider"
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
// the configurable read and timeout values from node settings.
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

// WebOptions carries resolved, non-secret web tool configuration. APIKey is
// resolved from config.json (plaintext or ${VAR}) at Worker setup; it is never
// logged or exposed in tool output.
type WebOptions struct {
	SearchProvider string
	SearchAPIKey   string
	SearchEndpoint string
	FetchEnabled   bool
}

// Options configures one Worker's optional tool capabilities.
type Options struct {
	Vision       bool
	Web          *WebOptions
	ArtifactsDir string
}

// Event is one completed tool execution observed by the Worker runtime.
type Event struct {
	Tool       string
	LatencyMs  int64
	Todos      []model.WorkerTodo
	TodosWrite bool
}

// Registry is one Worker's workspace-scoped tool dispatcher.
type Registry struct {
	root     *os.Root
	rootPath string
	limits   Limits
	options  Options

	observer atomic.Pointer[func(Event)]
	webCalls atomic.Int64
	webMu    sync.Mutex
	todosMu  sync.Mutex
	todos    []model.WorkerTodo
	skills   map[string]Skill

	// test-only deterministic I/O seams; nil in production.
	testIOHook  func(ctx context.Context, operation string)
	testSyncDir func(dir string) error
}

// MaxWebToolCalls bounds web_search/web_fetch calls per Worker.
const MaxWebToolCalls = 20

// New opens the project root for the lifetime of a Worker run.
func New(rootPath string, limits Limits) (*Registry, error) {
	return NewWithOptions(rootPath, limits, Options{})
}

// NewWithOptions opens the project root with optional vision/web capabilities.
func NewWithOptions(rootPath string, limits Limits, opts Options) (*Registry, error) {
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return nil, fmt.Errorf("open project root: %w", err)
	}
	return &Registry{root: root, rootPath: rootPath, limits: limits, options: opts}, nil
}

// SetObserver installs the per-Worker tool completion observer. It must be set
// before the registry is used concurrently.
func (r *Registry) SetObserver(fn func(Event)) {
	if fn == nil {
		r.observer.Store(nil)
		return
	}
	r.observer.Store(&fn)
}

// Close releases the project root handle.
func (r *Registry) Close() error { return r.root.Close() }

// Outcome is one tool result. Content is sent to the model; effects are
// committed to public Worker state only when the call succeeded.
type Outcome struct {
	Content      string
	ChangedPaths []string
	TestEvidence []string
	// Todos is non-nil only after a successful todo write and carries the
	// complete replacement list for the Worker-owned todo state.
	Todos []model.WorkerTodo
	// UnknownMutation marks a tool call whose workspace mutation may have
	// happened but whose durability/outcome could not be confirmed. The Worker
	// must interrupt with UnknownToolError instead of committing a result.
	UnknownMutation bool
	// InternalError carries the bounded diagnostic cause for UnknownMutation;
	// it is never included in the public Worker API or model content.
	InternalError error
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

func mutationFailure(err error, renamed bool) Outcome {
	out := failure(err)
	if renamed {
		out.UnknownMutation = true
		out.InternalError = err
	}
	return out
}

// Definitions returns the stable function schemas for every native tool.
func Definitions() []provider.Tool {
	return toolDefinitions()
}

// Definitions returns the schemas available to this Worker, omitting web tools
// that are not configured/enabled.
func (r *Registry) Definitions() []provider.Tool {
	defs := toolDefinitions()
	filtered := make([]provider.Tool, 0, len(defs))
	for _, def := range defs {
		switch def.Function.Name {
		case "web_search":
			if !r.hasWebSearch() {
				continue
			}
		case "web_fetch":
			if !r.hasWebFetch() {
				continue
			}
		}
		filtered = append(filtered, def)
	}
	return filtered
}

func (r *Registry) hasWebSearch() bool {
	if r.options.Web == nil || r.options.Web.SearchProvider == "" {
		return false
	}
	switch r.options.Web.SearchProvider {
	case "searxng":
		return r.options.Web.SearchEndpoint != ""
	case "brave", "tavily":
		return r.options.Web.SearchAPIKey != ""
	default:
		return false
	}
}

func (r *Registry) hasWebFetch() bool { return r.options.Web != nil && r.options.Web.FetchEnabled }

func toolDefinitions() []provider.Tool {
	defs := []provider.Tool{
		toolDef("read", "Read a UTF-8 text file inside the project root (or a frozen skill:// path). offset is a 1-based line number; output is bounded by line, byte, and file-size limits. Image files (.png/.jpg/.jpeg/.webp/.gif, <=5 MB) are returned as image content when the active model supports vision, otherwise as a bounded text note.", map[string]any{
			"path":   map[string]any{"type": "string", "description": "Project-relative file path."},
			"offset": map[string]any{"type": "integer", "minimum": 1, "description": "Optional 1-based first line."},
			"limit":  map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum lines."},
		}, []string{"path"}),
		toolDef("list", "List a project directory (default: project root), sorted by name.", map[string]any{
			"path": map[string]any{"type": "string", "description": "Optional project-relative directory."},
		}, nil),
		toolDef("glob", "Find project files/directories matching a relative glob pattern. '**' matches zero or more path segments. Honors .gitignore by default.", map[string]any{
			"pattern":          map[string]any{"type": "string", "description": "Project-relative glob pattern."},
			"limit":            map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum results."},
			"respectGitignore": map[string]any{"type": "boolean", "description": "Set false to include ignored files (default true)."},
		}, []string{"pattern"}),
		toolDef("grep", "Search project text files with a Go regular expression. Returns bounded matching lines. Honors .gitignore by default.", map[string]any{
			"pattern":          map[string]any{"type": "string", "description": "Go (RE2) regular expression."},
			"path":             map[string]any{"type": "string", "description": "Optional project-relative file or directory."},
			"glob":             map[string]any{"type": "string", "description": "Optional glob filter for searched files."},
			"limit":            map[string]any{"type": "integer", "minimum": 1, "description": "Optional maximum matches."},
			"respectGitignore": map[string]any{"type": "boolean", "description": "Set false to include ignored files (default true)."},
		}, []string{"pattern"}),
		toolDef("edit", "Replace exact strings in a UTF-8 project file atomically. Single edit: path + old_string + new_string (+ replace_all); old_string must be unique unless replace_all is true. Multi-edit: path + edits [{oldText,newText}] applied atomically all-or-nothing, each oldText matching exactly once.", map[string]any{
			"path":        map[string]any{"type": "string"},
			"old_string":  map[string]any{"type": "string"},
			"new_string":  map[string]any{"type": "string"},
			"replace_all": map[string]any{"type": "boolean"},
			"edits": map[string]any{
				"type": "array",
				"items": map[string]any{
					"type": "object",
					"properties": map[string]any{
						"oldText": map[string]any{"type": "string"},
						"newText": map[string]any{"type": "string"},
					},
					"required": []string{"oldText", "newText"},
				},
			},
		}, []string{"path"}),
		toolDef("write", "Create or replace a UTF-8 project file atomically.", map[string]any{
			"path":    map[string]any{"type": "string"},
			"content": map[string]any{"type": "string"},
		}, []string{"path", "content"}),
		toolDef("rename", "Rename or move a project file or directory within the project root. Refuses .git paths and existing destinations.", map[string]any{
			"path":    map[string]any{"type": "string", "description": "Existing project-relative source path."},
			"newPath": map[string]any{"type": "string", "description": "New project-relative destination path."},
		}, []string{"path", "newPath"}),
		toolDef("delete", "Delete a project file (or empty directory) within the project root. Refuses .git paths.", map[string]any{
			"path": map[string]any{"type": "string"},
		}, []string{"path"}),
		toolDef("bash", "Run a shell command as the node OS user with cwd at the project root (or a relative cwd). The shell is NOT sandboxed: it can access the network and host files. Bounded timeout and process-group cancellation apply, but descendants that create a new session/process group (setsid) may survive timeout/abort. Output waits are bounded.", map[string]any{
			"command":    map[string]any{"type": "string"},
			"cwd":        map[string]any{"type": "string", "description": "Optional project-relative working directory."},
			"timeout_ms": map[string]any{"type": "integer", "minimum": 1, "description": "Optional timeout; capped by the node."},
		}, []string{"command"}),
		toolDef("todo", "Read or replace the Worker's todo list for a multi-step brief. action is read or write; write requires items (up to 50; each content is at most 200 characters).", map[string]any{
			"action": map[string]any{"type": "string", "enum": []string{"read", "write"}},
			"items": map[string]any{
				"type": "array",
				"items": map[string]any{
					"type": "object",
					"properties": map[string]any{
						"content": map[string]any{"type": "string"},
						"status":  map[string]any{"type": "string", "enum": []string{"pending", "in_progress", "completed"}},
					},
					"required": []string{"content", "status"},
				},
			},
		}, []string{"action"}),
	}
	// Web tools are code-owned schemas; availability is filtered by options at
	// runtime (missing search config means no web_search tool).
	defs = append(defs, toolDef("web_fetch", "Fetch an https URL (http loopback only), bounded to 256 KiB and 15 seconds. Scripts/styles are stripped and extracted text is bounded to 32 KiB.", map[string]any{
		"url":      map[string]any{"type": "string"},
		"maxBytes": map[string]any{"type": "integer", "minimum": 1, "description": "Optional download byte cap (<=262144)."},
	}, []string{"url"}))
	defs = append(defs, toolDef("web_search", "Search the web through the configured Node search provider. Results are bounded to {title,url,snippet}.", map[string]any{
		"query":      map[string]any{"type": "string"},
		"maxResults": map[string]any{"type": "integer", "minimum": 1, "maximum": 10},
	}, []string{"query"}))
	return defs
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

const maxReadToolTimeout = 30 * time.Second

func isReadOnlyToolName(name string) bool {
	switch name {
	case "read", "list", "glob", "grep", "web_fetch", "web_search":
		return true
	default:
		return false
	}
}

// readToolTimeout derives the bounded per-call timeout for read-only tools
// from the existing command timeout limit.
func (r *Registry) readToolTimeout() time.Duration {
	timeout := r.limits.CommandTimeout
	if timeout <= 0 || timeout > maxReadToolTimeout {
		timeout = maxReadToolTimeout
	}
	return timeout
}

func (r *Registry) allowWebCall() bool {
	r.webMu.Lock()
	defer r.webMu.Unlock()
	if r.webCalls.Load() >= MaxWebToolCalls {
		return false
	}
	r.webCalls.Add(1)
	return true
}

// Run dispatches one model tool call. Errors are returned as model-visible
// tool failures rather than terminating the Worker loop. Read-only tools get a
// bounded per-call timeout that is distinct from parent Worker cancellation.
func (r *Registry) Run(ctx context.Context, name string, rawArgs json.RawMessage) (out Outcome) {
	started := time.Now()
	defer func() {
		if recovered := recover(); recovered != nil {
			out = failure(fmt.Errorf("tool failed unexpectedly: %v", recovered))
		}
		if fn := r.observer.Load(); fn != nil {
			ev := Event{Tool: name, LatencyMs: time.Since(started).Milliseconds()}
			if out.Todos != nil {
				ev.Todos = append([]model.WorkerTodo(nil), out.Todos...)
				ev.TodosWrite = true
			}
			(*fn)(ev)
		}
	}()
	if ctx == nil {
		ctx = context.Background()
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	if name == "web_fetch" || name == "web_search" {
		if !r.allowWebCall() {
			return failure(fmt.Errorf("web tool call limit reached (%d calls per worker)", MaxWebToolCalls))
		}
	}
	parentCtx := ctx
	if isReadOnlyToolName(name) {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, r.readToolTimeout())
		defer cancel()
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
	case "rename":
		out = r.runRename(ctx, rawArgs)
	case "delete":
		out = r.runDelete(ctx, rawArgs)
	case "bash":
		out = r.runBash(ctx, rawArgs)
	case "todo":
		out = r.runTodo(ctx, rawArgs)
	case "web_fetch":
		out = r.runWebFetch(ctx, rawArgs)
	case "web_search":
		out = r.runWebSearch(ctx, rawArgs)
	default:
		return failure(fmt.Errorf("unknown tool %q", name))
	}
	if isReadOnlyToolName(name) && parentCtx.Err() == nil && errors.Is(ctx.Err(), context.DeadlineExceeded) {
		return failure(fmt.Errorf("%s tool timed out", name))
	}
	return out
}
