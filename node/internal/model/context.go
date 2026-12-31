package model

// Persisted Worker context limits. Context checkpoints are internal recovery
// state; they are never exposed through the public Worker API or events.
const (
	MaxWorkerTestEvidence          = 20
	MaxPersistedWorkerContextBytes = 16 << 20
)

// Tool-call ledger states. A running non-idempotent tool whose outcome is not
// committed is never replayed; recovery marks the Worker interrupted instead.
const (
	ToolCallPending = "pending"
	ToolCallRunning = "running"
	ToolCallDone    = "done"
	ToolCallUnknown = "unknown"
)

// ContextMessage is the explicit persisted DTO for one canonical Worker model
// message in worker_messages.message_json. It is not the public Worker shape.
type ContextMessage struct {
	Role             string            `json:"role"`
	Content          string            `json:"content,omitempty"`
	ReasoningContent string            `json:"reasoningContent,omitempty"`
	ReasoningPresent bool              `json:"reasoningPresent,omitempty"`
	ToolCalls        []ContextToolCall `json:"toolCalls,omitempty"`
	ToolCallID       string            `json:"toolCallId,omitempty"`
}

type ContextToolCall struct {
	ID       string              `json:"id"`
	Type     string              `json:"type,omitempty"`
	Function ContextToolFunction `json:"function"`
}

type ContextToolFunction struct {
	Name      string `json:"name"`
	Arguments string `json:"arguments"`
}

// WorkerToolCall is one durable tool-call ledger row. AssistantOrdinal and
// CallIndex identify the call inside the latest committed assistant batch;
// ResultOrdinal points to its tool result row once State is done.
type WorkerToolCall struct {
	AssistantOrdinal int    `json:"assistantOrdinal"`
	CallIndex        int    `json:"callIndex"`
	CallID           string `json:"callId"`
	ToolName         string `json:"toolName"`
	State            string `json:"state"`
	ResultOrdinal    int    `json:"resultOrdinal"`
	StartedAt        string `json:"startedAt,omitempty"`
	CompletedAt      string `json:"completedAt,omitempty"`
	Error            string `json:"error,omitempty"`
}

// WorkerContext is a consistent snapshot of a Worker's internal recovery state.
type WorkerContext struct {
	Messages         []ContextMessage
	ToolCalls        []WorkerToolCall
	LastPromptTokens int
	AwaitingModel    bool
}

// IsReadOnlyTool reports tools that can safely be retried after an interrupted
// execution because they do not modify the workspace or host side effects.
func IsReadOnlyTool(name string) bool {
	switch name {
	case "read", "list", "glob", "grep", "web_fetch", "web_search":
		return true
	default:
		return false
	}
}

// IsIdempotentBarrierTool reports mutating tools that are nevertheless safe to
// replay after an interrupted run because they only replace deterministic
// Worker-owned state. They remain sequential barriers, not read-only calls.
func IsIdempotentBarrierTool(name string) bool {
	return name == "todo_write"
}

// IsReplayableTool reports tools whose running state may be replayed after a
// crash: read-only calls and idempotent barriers.
func IsReplayableTool(name string) bool {
	return IsReadOnlyTool(name) || IsIdempotentBarrierTool(name)
}

const WorkerContextInconsistentError = "worker recovery state is inconsistent; start a new worker"

// Omp interruption reasons are persisted as public bounded Worker errors.
const (
	OmpRestartInterruptedReason  = "omp session interrupted by node restart; not resumed"
	OmpShutdownInterruptedReason = "node shutdown"
)

// UnknownToolError names the tool whose side effects are uncertain. Mutating
// tools with an uncommitted running state are never replayed.
func UnknownToolError(toolName string) string {
	return "worker interrupted while " + toolName + " had unknown side effects; the tool was not replayed"
}
