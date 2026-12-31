package tools

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"unicode/utf8"
)

type webSearchResult struct {
	Title   string `json:"title"`
	URL     string `json:"url"`
	Snippet string `json:"snippet"`
}

type webSearchItem struct {
	Title       string `json:"title"`
	URL         string `json:"url"`
	Description string `json:"description"`
	Content     string `json:"content"`
	Snippet     string `json:"snippet"`
}

type webSearchPayload struct {
	Web *struct {
		Results []webSearchItem `json:"results"`
	} `json:"web"`
	Results []webSearchItem `json:"results"`
}

const (
	braveSearchEndpoint  = "https://api.search.brave.com/res/v1/web/search"
	tavilySearchEndpoint = "https://api.tavily.com/search"
)

func (r *Registry) runWebSearch(ctx context.Context, raw json.RawMessage) Outcome {
	if r.options.Web == nil || r.options.Web.SearchProvider == "" {
		return failure(errors.New("web_search is not configured in config.json"))
	}
	var args struct {
		Query      string `json:"query"`
		MaxResults int    `json:"maxResults"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	query := strings.TrimSpace(args.Query)
	if query == "" {
		return failure(errors.New("query is required"))
	}
	if utf8.RuneCountInString(query) > 400 || strings.ContainsAny(query, "\r\n\x00") {
		return failure(errors.New("query must be a single line of at most 400 characters"))
	}
	maxResults := args.MaxResults
	if maxResults == 0 {
		maxResults = 5
	}
	if maxResults < 1 || maxResults > 10 {
		return failure(errors.New("maxResults must be between 1 and 10"))
	}
	opt := r.options.Web
	provider := strings.ToLower(strings.TrimSpace(opt.SearchProvider))
	key := strings.TrimSpace(opt.SearchAPIKey)
	if (provider == "brave" || provider == "tavily") && key == "" {
		return failure(errors.New("web_search is not configured (missing API key)"))
	}
	reqCtx, cancel := context.WithTimeout(ctx, webToolTimeout)
	defer cancel()
	var req *http.Request
	var err error
	switch provider {
	case "brave":
		endpoint := braveSearchEndpoint
		if opt.SearchEndpoint != "" {
			base := strings.TrimRight(opt.SearchEndpoint, "/")
			if strings.HasSuffix(base, "/search") || strings.Contains(base, "/res/") {
				endpoint = base
			} else {
				endpoint = base + "/res/v1/web/search"
			}
		}
		u, perr := url.Parse(endpoint)
		if perr != nil {
			return failure(errors.New("invalid search endpoint"))
		}
		q := u.Query()
		q.Set("q", query)
		q.Set("count", strconv.Itoa(maxResults))
		u.RawQuery = q.Encode()
		req, err = http.NewRequestWithContext(reqCtx, http.MethodGet, u.String(), nil)
		if err == nil {
			req.Header.Set("X-Subscription-Token", key)
			req.Header.Set("Accept", "application/json")
		}
	case "tavily":
		endpoint := tavilySearchEndpoint
		if opt.SearchEndpoint != "" {
			base := strings.TrimRight(opt.SearchEndpoint, "/")
			if strings.HasSuffix(base, "/search") {
				endpoint = base
			} else {
				endpoint = base + "/search"
			}
		}
		payload, _ := json.Marshal(map[string]any{"query": query, "max_results": maxResults})
		req, err = http.NewRequestWithContext(reqCtx, http.MethodPost, endpoint, bytes.NewReader(payload))
		if err == nil {
			req.Header.Set("Authorization", "Bearer "+key)
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("Accept", "application/json")
		}
	case "searxng":
		if opt.SearchEndpoint == "" {
			return failure(errors.New("web.search.endpoint is required for searxng"))
		}
		base := strings.TrimRight(opt.SearchEndpoint, "/")
		if !strings.HasSuffix(base, "/search") {
			base += "/search"
		}
		u, perr := url.Parse(base)
		if perr != nil {
			return failure(errors.New("invalid search endpoint"))
		}
		q := u.Query()
		q.Set("q", query)
		q.Set("format", "json")
		u.RawQuery = q.Encode()
		req, err = http.NewRequestWithContext(reqCtx, http.MethodGet, u.String(), nil)
		if err == nil {
			req.Header.Set("Accept", "application/json")
		}
	default:
		return failure(errors.New("unsupported web search provider"))
	}
	if err != nil {
		return failure(errors.New("failed to build search request"))
	}
	req.Header.Set("User-Agent", webUserAgent)
	resp, err := newWebHTTPClient().Do(req)
	if err != nil {
		if reqCtx.Err() == context.DeadlineExceeded {
			return failure(errors.New("web search timed out"))
		}
		if ctx.Err() != nil {
			return failure(ctx.Err())
		}
		return failure(webErrorMessage(fmt.Errorf("web search failed: %w", err), key))
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxWebResponseBody+1))
	if err != nil {
		if reqCtx.Err() == context.DeadlineExceeded {
			return failure(errors.New("web search timed out"))
		}
		return failure(errors.New("web search read failed"))
	}
	if len(body) > maxWebResponseBody {
		return failure(errors.New("search response exceeds the size limit"))
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return failure(webStatusError(resp.StatusCode, key))
	}
	var payload webSearchPayload
	if err := json.Unmarshal(body, &payload); err != nil {
		return failure(errors.New("invalid search response"))
	}
	items := payload.Results
	if payload.Web != nil && len(payload.Web.Results) > 0 {
		items = payload.Web.Results
	}
	results := make([]webSearchResult, 0, min(maxResults, len(items)))
	for _, item := range items {
		if len(results) >= maxResults {
			break
		}
		title := truncateWebRunes(item.Title, 300)
		link := strings.TrimSpace(item.URL)
		if len(link) > 2048 {
			link = link[:2048]
		}
		snippet := item.Description
		if snippet == "" {
			snippet = item.Content
		}
		if snippet == "" {
			snippet = item.Snippet
		}
		if title == "" && link == "" {
			continue
		}
		results = append(results, webSearchResult{
			Title:   title,
			URL:     link,
			Snippet: collapseSnippet(snippet),
		})
	}
	return success(map[string]any{
		"provider": provider,
		"query":    query,
		"results":  results,
	}, Outcome{})
}
