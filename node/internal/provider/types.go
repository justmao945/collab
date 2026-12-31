// Package provider implements the allowlisted model gateways used by native
// Collab Workers. It owns wire conversion, HTTPS transport, and SSE parsing;
// it owns no credentials persistence, tools, or Worker state.
package provider

import (
	"context"
	"errors"
	"fmt"
	"strings"
)

// MaxProviderKeyBytes bounds plaintext provider API keys accepted in config.json.
const MaxProviderKeyBytes = 8192

// ProviderInfo is one fixed allowlisted provider exposed by the device API.
type ProviderInfo struct {
	ID   string
	Name string
}

var providerInfos = []ProviderInfo{
	{ID: "kimi-code", Name: "Kimi Code"},
	{ID: "opencode-go", Name: "OpenCode Go"},
}

// Providers returns the fixed allowlisted provider catalog.
func Providers() []ProviderInfo {
	return append([]ProviderInfo(nil), providerInfos...)
}

// LookupProvider resolves one allowlisted provider ID.
func LookupProvider(id string) (ProviderInfo, bool) {
	for _, p := range providerInfos {
		if p.ID == id {
			return p, true
		}
	}
	return ProviderInfo{}, false
}

// ErrNotConfigured means the selected provider has no configured API key.
var ErrNotConfigured = errors.New("provider credentials are not configured")

// ErrCredentialsUnavailable means the provider-key lookup failed.
var ErrCredentialsUnavailable = errors.New("provider credentials are unavailable")

// Tool describes one function tool sent to Chat Completions.
type Tool struct {
	Type     string       `json:"type"`
	Function ToolFunction `json:"function"`
}

// ToolFunction is the schema portion of a function tool.
type ToolFunction struct {
	Name        string         `json:"name"`
	Description string         `json:"description"`
	Parameters  map[string]any `json:"parameters"`
}

// ToolCall is an assistant tool call in the model context.
type ToolCall struct {
	ID       string           `json:"id"`
	Type     string           `json:"type"`
	Function ToolCallFunction `json:"function"`
}

// ToolCallFunction carries the function name and JSON argument text.
type ToolCallFunction struct {
	Name      string `json:"name"`
	Arguments string `json:"arguments"`
}

// ImagePart is one optional image attached to a model message. Data is
// standard base64 of a bounded image payload; Path/SHA256 are local metadata
// used only to rehydrate a persisted image reference and are never sent.
type ImagePart struct {
	Type     string `json:"type"`
	MimeType string `json:"mimeType"`
	Data     string `json:"data"`
	Path     string `json:"path,omitempty"`
	SHA256   string `json:"sha256,omitempty"`
}

// Message is one logical Chat Completions message in Worker context.
type Message struct {
	Role             string
	Content          string
	ReasoningContent string
	ReasoningPresent bool
	ToolCalls        []ToolCall
	ToolCallID       string
	Images           []ImagePart
}

// Usage is token accounting reported by one completion. Reported is false when
// the stream contained no usage block.
type Usage struct {
	PromptTokens     int
	CompletionTokens int
	CacheHitTokens   int
	Reported         bool
}

// Request is one model round. Provider, ModelID, and Effort come from the
// Worker's immutable snapshot.
type Request struct {
	Provider  string
	ModelID   string
	Effort    string
	SessionID string
	Messages  []Message
	Tools     []Tool
	// DisableRetry is set by the Worker once any assistant content or tool
	// call has been persisted in its checkpoint, keeping retries idempotent.
	DisableRetry bool
}

// Result is one fully accumulated assistant completion.
type Result struct {
	Message Message
	Usage   Usage
	// GenerationMs is the measured output interval from the first output
	// fragment (content, reasoning, or tool-call field) to the last one in
	// milliseconds. It is 0 when the interval is not measurable.
	GenerationMs int64
	FinishReason string
	// Retries counts provider-level retries performed before this result.
	Retries int
}

// Streamer is the single-round model boundary. Implementations must honor ctx
// cancellation and return only after the HTTP response/tool stream is closed.
type Streamer interface {
	Stream(ctx context.Context, req Request, onOutput func()) (Result, error)
}

// Compat describes the provider-specific parts of the Chat Completions wire
// contract observed in craft's provider adapters.
type Compat struct {
	SupportsToolChoice bool
	EmptyToolContent   *string
}

// Spec is an executable, code-owned provider/model definition.
type Spec struct {
	Provider      string
	ModelID       string
	WireModel     string
	BaseURL       string
	ContextWindow int
	Efforts       []string
	DefaultEffort string
	Compat        Compat
	SessionHeader string
	UserAgent     string
	// Vision reports whether the provider/model accepts image content parts.
	// Unknown models stay false (conservative).
	Vision bool
}

var stringDot = "."

var specs = []Spec{
	{
		Provider:      "opencode-go",
		ModelID:       "deepseek-v4.1-flash",
		WireModel:     "deepseek-v4.1-flash",
		BaseURL:       "https://opencode.ai/inference/go/openai/v1/chat/completions",
		ContextWindow: 1_000_000,
		Efforts:       []string{"low", "high", "max"},
		DefaultEffort: "high",
		Compat: Compat{
			SupportsToolChoice: false,
			EmptyToolContent:   &stringDot,
		},
		SessionHeader: "x-opencode-session",
		UserAgent:     "KaiwuCraft/0.1",
		Vision:        false,
	},
	{
		Provider:      "kimi-code",
		ModelID:       "k3.1-pro",
		WireModel:     "k3.1-pro",
		BaseURL:       "https://api.kimi.com/coding/v1/chat/completions",
		ContextWindow: 1_048_576,
		Efforts:       []string{"low", "high", "max"},
		DefaultEffort: "high",
		Compat: Compat{
			SupportsToolChoice: true,
			EmptyToolContent:   nil,
		},
		UserAgent: "KaiwuCraft/0.1",
		Vision:    true,
	},
	{
		Provider:      "kimi-code",
		ModelID:       "k3.2-flash",
		WireModel:     "k3.2-flash",
		BaseURL:       "https://api.kimi.com/coding/v1/chat/completions",
		ContextWindow: 1_048_576,
		Efforts:       []string{"low", "high", "max"},
		DefaultEffort: "high",
		Compat: Compat{
			SupportsToolChoice: true,
			EmptyToolContent:   nil,
		},
		UserAgent: "KaiwuCraft/0.1",
		Vision:    false,
	},
}

// Lookup resolves an executable provider/model pair. Unknown combinations are
// never guessed or redirected.
func Lookup(providerID, modelID string) (Spec, bool) {
	for _, s := range specs {
		if s.Provider == providerID && s.ModelID == modelID {
			return cloneSpec(s), true
		}
	}
	return Spec{}, false
}

func cloneSpec(s Spec) Spec {
	s.Efforts = append([]string(nil), s.Efforts...)
	return s
}

// ResolveEffort returns the effective effort for an executable spec. An empty
// effort selects the model's fixed default.
func ResolveEffort(s Spec, effort string) (string, error) {
	effort = strings.TrimSpace(effort)
	if effort == "" {
		effort = s.DefaultEffort
	}
	for _, allowed := range s.Efforts {
		if allowed == effort {
			return effort, nil
		}
	}
	return "", fmt.Errorf("effort %q is not supported for %s/%s", effort, s.Provider, s.ModelID)
}
