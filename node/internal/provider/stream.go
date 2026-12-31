package provider

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"sort"
	"strings"
	"time"
)

// Error is a provider-reported or protocol error. Its message is safe to
// surface after bounded redaction; request headers and bodies are never included.
type Error struct {
	Status  int
	Message string
	// Class is the bounded failure class (rate_limited, server_error,
	// network, ...). RetryAfter and Retries record provider retry metadata.
	Class         string
	RetryAfter    time.Duration
	RetryAfterSet bool
	Retries       int
	Exhausted     bool
}

func (e *Error) Error() string {
	base := e.Message
	if e.Status > 0 {
		base = fmt.Sprintf("model request failed (%d): %s", e.Status, e.Message)
	}
	class := e.Class
	if class == "" && e.Status > 0 {
		if inferred, _ := classifyStatus(e.Status); inferred != "" {
			class = inferred
		}
	}
	if class != "" {
		return base + " [" + class + "]"
	}
	return base
}

type streamUsage struct {
	PromptTokens        int  `json:"prompt_tokens"`
	CompletionTokens    *int `json:"completion_tokens"`
	TotalTokens         *int `json:"total_tokens"`
	PromptCacheHit      *int `json:"prompt_cache_hit_tokens"`
	PromptCacheMiss     *int `json:"prompt_cache_miss_tokens"`
	PromptTokensDetails *struct {
		CachedTokens *int `json:"cached_tokens"`
	} `json:"prompt_tokens_details"`
}

type streamFragment struct {
	Index    int     `json:"index"`
	ID       *string `json:"id"`
	Type     *string `json:"type"`
	Function *struct {
		Name      *string `json:"name"`
		Arguments *string `json:"arguments"`
	} `json:"function"`
}

type streamDelta struct {
	Content          *string          `json:"content"`
	ReasoningContent *string          `json:"reasoning_content"`
	ToolCalls        []streamFragment `json:"tool_calls"`
}

type streamChoice struct {
	Delta        *streamDelta `json:"delta"`
	FinishReason *string      `json:"finish_reason"`
}

type streamChunk struct {
	Choices []streamChoice `json:"choices"`
	Usage   *streamUsage   `json:"usage"`
	Error   *struct {
		Message string `json:"message"`
	} `json:"error"`
}

const (
	maxEventLineBytes = 4 << 20
	maxEventBytes     = 8 << 20
	maxToolCalls      = 256
)

type streamCall struct {
	id        string
	name      string
	arguments strings.Builder
}

// completion accumulates one OpenAI-compatible SSE response.
type completion struct {
	content       strings.Builder
	reasoning     strings.Builder
	calls         map[int]*streamCall
	finishReason  string
	usage         Usage
	onOutput      func()
	now           func() time.Time
	sawOutput     bool
	firstOutputAt time.Time
	lastOutputAt  time.Time
}

func newCompletion(onOutput func(), now func() time.Time) *completion {
	if now == nil {
		now = time.Now
	}
	return &completion{calls: map[int]*streamCall{}, onOutput: onOutput, now: now}
}

func (c *completion) markOutput() {
	at := c.now()
	if c.firstOutputAt.IsZero() {
		c.firstOutputAt = at
	}
	c.lastOutputAt = at
	if !c.sawOutput {
		c.sawOutput = true
		if c.onOutput != nil {
			c.onOutput()
		}
	}
}

var doneMarker = []byte("[DONE]")

func (c *completion) push(payload []byte) (done bool, err error) {
	if bytes.Equal(bytes.TrimSpace(payload), doneMarker) {
		return true, nil
	}
	var chunk streamChunk
	if err := json.Unmarshal(payload, &chunk); err != nil {
		return false, fmt.Errorf("malformed model stream chunk: %w", err)
	}
	if chunk.Error != nil {
		msg := strings.TrimSpace(chunk.Error.Message)
		if msg == "" {
			msg = "model stream reported an error"
		}
		return false, &Error{Message: msg}
	}
	if chunk.Usage != nil {
		c.usage.Reported = true
		c.usage.PromptTokens = chunk.Usage.PromptTokens
		c.usage.CompletionTokens = 0
		if chunk.Usage.CompletionTokens != nil {
			c.usage.CompletionTokens = *chunk.Usage.CompletionTokens
		}
		c.usage.CacheHitTokens = 0
		if chunk.Usage.PromptCacheHit != nil {
			c.usage.CacheHitTokens = *chunk.Usage.PromptCacheHit
		} else if chunk.Usage.PromptTokensDetails != nil && chunk.Usage.PromptTokensDetails.CachedTokens != nil {
			c.usage.CacheHitTokens = *chunk.Usage.PromptTokensDetails.CachedTokens
		}
	}
	for _, choice := range chunk.Choices {
		if choice.FinishReason != nil {
			c.finishReason = *choice.FinishReason
		}
		delta := choice.Delta
		if delta == nil {
			continue
		}
		if delta.Content != nil && *delta.Content != "" {
			c.markOutput()
			c.content.WriteString(*delta.Content)
		}
		if delta.ReasoningContent != nil && *delta.ReasoningContent != "" {
			c.markOutput()
			c.reasoning.WriteString(*delta.ReasoningContent)
		}
		for _, fragment := range delta.ToolCalls {
			if fragment.Index < 0 || fragment.Index >= maxToolCalls {
				return false, fmt.Errorf("model tool-call index %d is out of range", fragment.Index)
			}
			var hasField bool
			if fragment.ID != nil && *fragment.ID != "" {
				hasField = true
			}
			if fragment.Function != nil {
				if fragment.Function.Name != nil && *fragment.Function.Name != "" {
					hasField = true
				}
				if fragment.Function.Arguments != nil && *fragment.Function.Arguments != "" {
					hasField = true
				}
			}
			if !hasField {
				continue
			}
			c.markOutput()
			call := c.calls[fragment.Index]
			if call == nil {
				call = &streamCall{}
				c.calls[fragment.Index] = call
			}
			if fragment.ID != nil && *fragment.ID != "" {
				if call.id == "" {
					call.id = *fragment.ID
				}
			}
			if fragment.Function != nil {
				if fragment.Function.Name != nil && *fragment.Function.Name != "" {
					call.name += *fragment.Function.Name
				}
				if fragment.Function.Arguments != nil && *fragment.Function.Arguments != "" {
					call.arguments.WriteString(*fragment.Function.Arguments)
				}
			}
		}
	}
	return false, nil
}

func (c *completion) final() (Result, error) {
	if strings.TrimSpace(c.finishReason) == "" {
		return Result{}, errors.New("model stream ended without a finish_reason")
	}
	return c.result(), nil
}

func (c *completion) result() Result {
	msg := Message{
		Role:             "assistant",
		Content:          c.content.String(),
		ReasoningContent: c.reasoning.String(),
		ReasoningPresent: c.reasoning.Len() > 0,
	}
	if len(c.calls) > 0 {
		indexes := make([]int, 0, len(c.calls))
		for idx := range c.calls {
			indexes = append(indexes, idx)
		}
		sort.Ints(indexes)
		calls := make([]ToolCall, 0, len(indexes))
		for _, idx := range indexes {
			call := c.calls[idx]
			calls = append(calls, ToolCall{
				ID:   call.id,
				Type: "function",
				Function: ToolCallFunction{
					Name:      call.name,
					Arguments: call.arguments.String(),
				},
			})
		}
		msg.ToolCalls = calls
	}
	var generationMs int64
	if !c.firstOutputAt.IsZero() && !c.lastOutputAt.IsZero() {
		if duration := c.lastOutputAt.Sub(c.firstOutputAt); duration > 0 {
			generationMs = duration.Milliseconds()
		}
	}
	return Result{
		Message:      msg,
		Usage:        c.usage,
		GenerationMs: generationMs,
		FinishReason: c.finishReason,
	}
}

type boundedReader struct {
	r         io.Reader
	remaining int64
}

func (r *boundedReader) Read(p []byte) (int, error) {
	if r.remaining < 0 {
		return 0, errors.New("model stream exceeded the maximum byte limit")
	}
	if r.remaining == 0 {
		var probe [1]byte
		n, err := r.r.Read(probe[:])
		if n > 0 {
			return 0, errors.New("model stream exceeded the maximum byte limit")
		}
		return 0, err
	}
	if int64(len(p)) > r.remaining {
		p = p[:r.remaining]
	}
	n, err := r.r.Read(p)
	r.remaining -= int64(n)
	return n, err
}

// readSSELine reads one logical line with a hard byte limit.
func readSSELine(r *bufio.Reader, max int) (string, error) {
	var b strings.Builder
	for {
		part, err := r.ReadSlice('\n')
		if b.Len()+len(part) > max {
			return "", errors.New("model stream line exceeded the maximum length")
		}
		b.Write(part)
		if err == nil {
			return b.String(), nil
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if errors.Is(err, io.EOF) && b.Len() > 0 {
			return b.String(), nil
		}
		if errors.Is(err, io.EOF) {
			return "", io.EOF
		}
		return "", err
	}
}

// parseSSE consumes an SSE byte stream and builds the assistant result. It
// requires a successful stream terminator ([DONE]) or clean EOF after data.
func parseSSE(r io.Reader, onOutput func()) (Result, error) {
	return parseSSEWithClock(r, onOutput, time.Now)
}

func parseSSEWithClock(r io.Reader, onOutput func(), now func() time.Time) (Result, error) {
	limited := &boundedReader{r: r, remaining: 32 << 20}
	reader := bufio.NewReaderSize(limited, 32<<10)
	comp := newCompletion(onOutput, now)
	var data []byte
	dispatch := func() (bool, error) {
		if len(data) == 0 {
			return false, nil
		}
		done, err := comp.push(data)
		data = data[:0]
		return done, err
	}
	for {
		line, err := readSSELine(reader, maxEventLineBytes)
		if err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			return Result{}, err
		}
		line = strings.TrimSuffix(line, "\n")
		line = strings.TrimSuffix(line, "\r")
		if line == "" {
			done, perr := dispatch()
			if perr != nil {
				return Result{}, perr
			}
			if done {
				return comp.final()
			}
			continue
		}
		if strings.HasPrefix(line, ":") {
			continue
		}
		field, value, found := strings.Cut(line, ":")
		if !found {
			field, value = line, ""
		}
		if field != "data" {
			continue
		}
		value = strings.TrimPrefix(value, " ")
		if len(data)+len(value)+1 > maxEventBytes {
			return Result{}, errors.New("model stream event exceeded the maximum length")
		}
		if len(data) > 0 {
			data = append(data, '\n')
		}
		data = append(data, value...)
	}
	// A stream may end cleanly without a trailing blank line.
	if done, err := dispatch(); err != nil {
		return Result{}, err
	} else if done {
		return comp.final()
	}
	if !comp.sawOutput && comp.finishReason == "" && !comp.usage.Reported {
		return Result{}, errors.New("model stream ended without data")
	}
	return comp.final()
}
