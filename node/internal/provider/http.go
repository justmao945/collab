package provider

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"time"
)

const (
	defaultConnectTimeout = 15 * time.Second
	defaultHeaderTimeout  = 30 * time.Second
	defaultStreamStall    = 120 * time.Second
	maxErrorBodyBytes     = 64 << 10
)

// Client is the production OpenAI-compatible Chat Completions client. It has
// no configurable endpoint: every request goes to the allowlisted registry URL
// and redirects are refused so credentials cannot be forwarded elsewhere.
type Client struct {
	keys   map[string]string
	lookup func(providerID string) (string, error)
	http   *http.Client
	stall  time.Duration
}

// New constructs a client with a fixed provider-id to API-key map over the
// code-owned endpoint registry. It is used by tests and deterministic fake
// transports; production uses NewWithKeyLookup. base may be nil or carry a
// fake Transport in tests. The caller's redirect and timeout settings are
// replaced.
func New(keys map[string]string, base *http.Client) *Client {
	copiedKeys := make(map[string]string, len(keys))
	for k, v := range keys {
		copiedKeys[k] = v
	}
	return newClient(base, copiedKeys, nil)
}

// NewWithKeyLookup constructs a client that resolves the provider key for
// every model round, so saved or cleared local credentials take effect without
// a restart. A nil key with nil error means the provider is not configured.
func NewWithKeyLookup(lookup func(providerID string) (string, error), base *http.Client) *Client {
	return newClient(base, nil, lookup)
}

func newClient(base *http.Client, keys map[string]string, lookup func(providerID string) (string, error)) *Client {
	if base == nil {
		base = &http.Client{}
	}
	hc := *base
	hc.Timeout = 0
	hc.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	if hc.Transport == nil {
		transport := http.DefaultTransport.(*http.Transport).Clone()
		transport.Proxy = http.ProxyFromEnvironment
		transport.DialContext = (&net.Dialer{Timeout: defaultConnectTimeout, KeepAlive: 30 * time.Second}).DialContext
		transport.TLSHandshakeTimeout = defaultConnectTimeout
		transport.ResponseHeaderTimeout = defaultHeaderTimeout
		hc.Transport = transport
	}
	return &Client{keys: keys, lookup: lookup, http: &hc, stall: defaultStreamStall}
}

func (c *Client) resolveKey(providerID string) (string, error) {
	if c.lookup != nil {
		key, err := c.lookup(providerID)
		if err != nil {
			return "", err
		}
		return strings.TrimSpace(key), nil
	}
	return strings.TrimSpace(c.keys[providerID]), nil
}

type idleBody struct {
	rc    io.ReadCloser
	timer *time.Timer
	stall time.Duration
}

func (b *idleBody) Read(p []byte) (int, error) {
	n, err := b.rc.Read(p)
	if n > 0 {
		b.timer.Reset(b.stall)
	}
	return n, err
}

func (b *idleBody) Close() error { return b.rc.Close() }

func sanitizeProviderKey(message, key string) string {
	if key == "" {
		return message
	}
	return strings.ReplaceAll(message, key, "[redacted]")
}

func errorMessageFromBody(body []byte) string {
	var payload struct {
		Error struct {
			Message string `json:"message"`
		} `json:"error"`
	}
	if err := json.Unmarshal(body, &payload); err == nil && strings.TrimSpace(payload.Error.Message) != "" {
		return strings.TrimSpace(payload.Error.Message)
	}
	return ""
}

func (c *Client) doStream(ctx context.Context, req Request, spec Spec, effort string, onOutput func()) (Result, error) {
	key, err := c.resolveKey(spec.Provider)
	if err != nil {
		return Result{}, fmt.Errorf("%w: %w", ErrCredentialsUnavailable, err)
	}
	if key == "" {
		return Result{}, fmt.Errorf("%w: configure an API key in Node Config on the mobile app", ErrNotConfigured)
	}
	bodyMap, err := buildChatBody(spec, req, effort)
	if err != nil {
		return Result{}, err
	}
	rawBody, err := json.Marshal(bodyMap)
	if err != nil {
		return Result{}, fmt.Errorf("encode model request: %w", err)
	}

	reqCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	var stalled atomic.Bool
	timer := time.AfterFunc(c.stall, func() {
		stalled.Store(true)
		cancel()
	})
	defer timer.Stop()

	httpReq, err := http.NewRequestWithContext(reqCtx, http.MethodPost, spec.BaseURL, bytes.NewReader(rawBody))
	if err != nil {
		return Result{}, fmt.Errorf("build model request: %w", err)
	}
	httpReq.Header.Set("Authorization", "Bearer "+key)
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("Accept", "text/event-stream")
	httpReq.Header.Set("User-Agent", spec.UserAgent)
	if spec.SessionHeader != "" {
		sessionID := strings.TrimSpace(req.SessionID)
		if sessionID == "" {
			return Result{}, errors.New("worker session id is required for this provider")
		}
		httpReq.Header.Set(spec.SessionHeader, sessionID)
	}

	response, err := c.http.Do(httpReq)
	if err != nil {
		if ctx.Err() != nil {
			return Result{}, ctx.Err()
		}
		if stalled.Load() {
			return Result{}, &Error{Message: "model request timed out before response headers"}
		}
		return Result{}, fmt.Errorf("model request failed: %w", err)
	}
	defer response.Body.Close()
	timer.Reset(c.stall)

	if response.StatusCode < 200 || response.StatusCode >= 300 {
		bounded, _ := io.ReadAll(io.LimitReader(response.Body, maxErrorBodyBytes))
		message := errorMessageFromBody(bounded)
		if response.StatusCode >= 300 && response.StatusCode < 400 {
			message = "redirects are not allowed"
		} else if message == "" {
			message = "provider rejected the request"
		}
		return Result{}, &Error{Status: response.StatusCode, Message: sanitizeProviderKey(message, key)}
	}
	if contentType := strings.ToLower(response.Header.Get("Content-Type")); contentType != "" &&
		!strings.Contains(contentType, "text/event-stream") &&
		!strings.Contains(contentType, "application/json") {
		return Result{}, fmt.Errorf("model response has unsupported content type %q", contentType)
	}

	body := &idleBody{rc: response.Body, timer: timer, stall: c.stall}
	result, err := parseSSE(body, onOutput)
	if err != nil {
		if ctx.Err() != nil {
			return Result{}, ctx.Err()
		}
		if stalled.Load() {
			return Result{}, &Error{Message: "model stream stalled"}
		}
		if strings.Contains(err.Error(), key) {
			return Result{}, errors.New(sanitizeProviderKey(err.Error(), key))
		}
		return Result{}, err
	}
	return result, nil
}

// Stream implements Streamer using one HTTPS POST and one SSE response.
func (c *Client) Stream(ctx context.Context, req Request, onOutput func()) (Result, error) {
	spec, ok := Lookup(req.Provider, req.ModelID)
	if !ok {
		return Result{}, fmt.Errorf("provider/model %s/%s is not supported by the native Worker runtime", req.Provider, req.ModelID)
	}
	effort, err := ResolveEffort(spec, req.Effort)
	if err != nil {
		return Result{}, err
	}
	return c.doStream(ctx, req, spec, effort, onOutput)
}
