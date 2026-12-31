package mcp

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type httpTransport struct {
	id       string
	url      string
	headers  map[string]string
	timeout  time.Duration
	client   *http.Client
	redactor *Redactor
	logf     func(level, source, message string)

	nextID atomic.Int64

	mu              sync.Mutex
	sessionID       string
	protocolVersion string
	closed          bool
}

func newHTTPTransport(cfg resolvedConfig, redactor *Redactor, logf func(level, source, message string)) *httpTransport {
	var base *http.Transport
	if def, ok := http.DefaultTransport.(*http.Transport); ok {
		base = def.Clone()
	} else {
		base = &http.Transport{Proxy: http.ProxyFromEnvironment}
	}
	client := &http.Client{
		Transport: base,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	return &httpTransport{
		id: cfg.ID, url: cfg.URL,
		headers:  cfg.Headers,
		timeout:  time.Duration(cfg.TimeoutMs) * time.Millisecond,
		client:   client,
		redactor: redactor,
		logf:     logf,
	}
}

func (t *httpTransport) SetProtocolVersion(v string) {
	t.mu.Lock()
	t.protocolVersion = v
	t.mu.Unlock()
}

func (t *httpTransport) Healthy() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return !t.closed
}

func (t *httpTransport) Close() {
	t.mu.Lock()
	t.closed = true
	t.mu.Unlock()
	t.client.CloseIdleConnections()
}

func (t *httpTransport) Call(ctx context.Context, method string, params any) (json.RawMessage, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	id := t.nextID.Add(1)
	body, err := encodeRequest(id, method, params)
	if err != nil {
		return nil, err
	}
	callCtx, cancel := context.WithTimeout(ctx, t.timeout)
	defer cancel()
	resp, err := t.do(callCtx, body)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if strings.Contains(strings.ToLower(resp.Header.Get("Content-Type")), "text/event-stream") {
		data, err := readBodyLimited(resp.Body, maxRPCResponseBytes)
		if err != nil {
			return nil, err
		}
		return parseSSEResponse(data, id)
	}
	data, err := readBodyLimited(resp.Body, maxRPCResponseBytes)
	if err != nil {
		return nil, err
	}
	result, rpcErr, ok := findRPCResponse(data, id)
	if !ok {
		return nil, errors.New("MCP HTTP response is not a matching JSON-RPC response")
	}
	if rpcErr != nil {
		return nil, rpcErr
	}
	return result, nil
}

func (t *httpTransport) Notify(ctx context.Context, method string, params any) error {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	body, err := encodeNotification(method, params)
	if err != nil {
		return err
	}
	callCtx, cancel := context.WithTimeout(ctx, t.timeout)
	defer cancel()
	resp, err := t.do(callCtx, body)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
	return nil
}

func (t *httpTransport) do(ctx context.Context, body []byte) (*http.Response, error) {
	t.mu.Lock()
	if t.closed {
		t.mu.Unlock()
		return nil, errors.New("MCP HTTP client is closed")
	}
	sessionID := t.sessionID
	protocolVersion := t.protocolVersion
	t.mu.Unlock()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, t.url, bytes.NewReader(body))
	if err != nil {
		return nil, errors.New("invalid MCP HTTP request")
	}
	for name, value := range t.headers {
		req.Header.Set(name, value)
	}
	if req.Header.Get("Content-Type") == "" {
		req.Header.Set("Content-Type", "application/json")
	}
	if req.Header.Get("Accept") == "" {
		req.Header.Set("Accept", "application/json, text/event-stream")
	}
	if sessionID != "" {
		req.Header.Set("Mcp-Session-Id", sessionID)
	}
	if protocolVersion != "" {
		req.Header.Set("MCP-Protocol-Version", protocolVersion)
	}
	resp, err := t.client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, errors.New("MCP HTTP transport error")
	}
	if session := resp.Header.Get("Mcp-Session-Id"); session != "" {
		t.mu.Lock()
		t.sessionID = session
		t.mu.Unlock()
	}
	if resp.StatusCode >= 300 && resp.StatusCode < 400 {
		resp.Body.Close()
		return nil, errors.New("MCP HTTP redirect refused")
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		resp.Body.Close()
		return nil, fmt.Errorf("MCP HTTP status %d", resp.StatusCode)
	}
	return resp, nil
}

func readBodyLimited(r io.Reader, max int) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(r, int64(max)+1))
	if err != nil {
		return nil, errors.New("MCP HTTP response read failed")
	}
	if len(data) > max {
		return nil, errors.New("MCP HTTP response exceeds size limit")
	}
	return data, nil
}

func findRPCResponse(raw []byte, id int64) (json.RawMessage, error, bool) {
	var env rpcEnvelope
	if err := json.Unmarshal(raw, &env); err == nil && len(env.ID) > 0 && responseIDMatches(env.ID, id) {
		if env.Error != nil {
			return nil, env.Error, true
		}
		return env.Result, nil, true
	}
	var list []json.RawMessage
	if err := json.Unmarshal(raw, &list); err == nil {
		for _, item := range list {
			env = rpcEnvelope{}
			if err := json.Unmarshal(item, &env); err != nil || len(env.ID) == 0 || !responseIDMatches(env.ID, id) {
				continue
			}
			if env.Error != nil {
				return nil, env.Error, true
			}
			return env.Result, nil, true
		}
	}
	return nil, nil, false
}

func parseSSEResponse(data []byte, id int64) (json.RawMessage, error) {
	scanner := bufio.NewScanner(bytes.NewReader(data))
	scanner.Buffer(make([]byte, 0, 64<<10), maxRPCResponseBytes)
	dataLines := []string{}
	dispatch := func() (json.RawMessage, error, bool) {
		if len(dataLines) == 0 {
			return nil, nil, false
		}
		payload := strings.Join(dataLines, "\n")
		dataLines = dataLines[:0]
		result, rpcErr, ok := findRPCResponse([]byte(payload), id)
		return result, rpcErr, ok
	}
	for scanner.Scan() {
		line := strings.TrimSuffix(scanner.Text(), "\r")
		if line == "" {
			result, rpcErr, ok := dispatch()
			if ok {
				if rpcErr != nil {
					return nil, rpcErr
				}
				return result, nil
			}
			continue
		}
		if strings.HasPrefix(line, ":") {
			continue
		}
		if strings.HasPrefix(line, "data:") {
			v := strings.TrimPrefix(line, "data:")
			v = strings.TrimPrefix(v, " ")
			dataLines = append(dataLines, v)
		}
	}
	if err := scanner.Err(); err != nil {
		return nil, errors.New("MCP SSE response is invalid")
	}
	result, rpcErr, ok := dispatch()
	if !ok {
		return nil, errors.New("MCP SSE response missing matching response")
	}
	if rpcErr != nil {
		return nil, rpcErr
	}
	return result, nil
}

func parseURL(raw string) (*url.URL, error) {
	return url.Parse(raw)
}

func isLoopbackHost(host string) bool {
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}
