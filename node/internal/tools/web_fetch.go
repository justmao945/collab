package tools

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"strings"
)

func (r *Registry) runWebFetch(ctx context.Context, raw json.RawMessage) Outcome {
	if r.options.Web == nil || !r.options.Web.FetchEnabled {
		return failure(errors.New("web_fetch is not enabled in config.json"))
	}
	var args struct {
		URL      string `json:"url"`
		MaxBytes int    `json:"maxBytes"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	u, err := validateWebURL(args.URL)
	if err != nil {
		return failure(err)
	}
	limit := args.MaxBytes
	if limit <= 0 || limit > maxFetchDownload {
		limit = maxFetchDownload
	}
	reqCtx, cancel := context.WithTimeout(ctx, webToolTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, u.String(), nil)
	if err != nil {
		return failure(errors.New("invalid fetch request"))
	}
	req.Header.Set("User-Agent", webUserAgent)
	req.Header.Set("Accept", "text/html, application/xhtml+xml, text/plain, application/json;q=0.9, */*;q=0.1")
	client := newWebHTTPClient()
	resp, err := client.Do(req)
	if err != nil {
		if reqCtx.Err() == context.DeadlineExceeded {
			return failure(errors.New("web fetch timed out"))
		}
		if ctx.Err() != nil {
			return failure(ctx.Err())
		}
		return failure(webErrorMessage(fmt.Errorf("web fetch failed: %w", err), ""))
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return failure(webStatusError(resp.StatusCode, ""))
	}
	contentType := resp.Header.Get("Content-Type")
	mediaType := ""
	if contentType != "" {
		if parsed, _, perr := mime.ParseMediaType(contentType); perr == nil {
			mediaType = strings.ToLower(parsed)
		} else {
			mediaType = strings.ToLower(strings.TrimSpace(contentType))
		}
	}
	rawBody, err := io.ReadAll(io.LimitReader(resp.Body, int64(limit)+1))
	if err != nil {
		if reqCtx.Err() == context.DeadlineExceeded {
			return failure(errors.New("web fetch timed out"))
		}
		return failure(errors.New("web fetch read failed"))
	}
	truncated := false
	if len(rawBody) > limit {
		rawBody = rawBody[:limit]
		truncated = true
	}
	if !isTextualMediaType(mediaType) {
		return failure(fmt.Errorf("unsupported content type %q", mediaType))
	}
	var text string
	if mediaType == "text/html" || mediaType == "application/xhtml+xml" {
		text = extractHTMLText(string(rawBody))
	} else {
		text = strings.TrimSpace(string(rawBody))
	}
	if len(text) > maxFetchTextBytes {
		text = truncateWebText(text, maxFetchTextBytes)
		truncated = true
	}
	finalURL := u.String()
	if resp.Request != nil && resp.Request.URL != nil {
		finalURL = resp.Request.URL.String()
	}
	return success(map[string]any{
		"url":         u.String(),
		"finalUrl":    finalURL,
		"status":      resp.StatusCode,
		"contentType": mediaType,
		"bytes":       len(rawBody),
		"truncated":   truncated,
		"text":        text,
	}, Outcome{})
}

func isTextualMediaType(mediaType string) bool {
	if mediaType == "" {
		return true
	}
	switch mediaType {
	case "text/html", "application/xhtml+xml", "text/plain", "application/json",
		"application/xml", "text/xml", "text/markdown":
		return true
	}
	return strings.HasPrefix(mediaType, "text/")
}
