package config

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"regexp"
	"strings"
)

// WebConfig is the optional desktop-authored "web" block that enables the
// native web_search/web_fetch tools. An absent block disables both tools; the
// Node never writes it on bootstrap and never rewrites config.json.
type WebConfig struct {
	Search *WebSearchConfig `json:"search,omitempty"`
	Fetch  *WebFetchConfig  `json:"fetch,omitempty"`
}

// WebSearchConfig configures one search provider. APIKey is plaintext or a
// ${VAR} environment reference resolved only at request time; secrets are
// never logged or passed to child environments.
type WebSearchConfig struct {
	Provider string `json:"provider"`
	APIKey   string `json:"apiKey,omitempty"`
	Endpoint string `json:"endpoint,omitempty"`
}

// WebFetchConfig enables bounded HTTPS page fetching.
type WebFetchConfig struct {
	Enabled bool `json:"enabled"`
}

var envRefPattern = regexp.MustCompile(`^\$\{([A-Za-z_][A-Za-z0-9_]*)\}$`)

var webSearchProviders = map[string]bool{
	"brave": true, "tavily": true, "searxng": true,
}

func isLoopbackHost(host string) bool {
	h := strings.Trim(host, "[]")
	if strings.EqualFold(h, "localhost") {
		return true
	}
	ip := net.ParseIP(h)
	return ip != nil && ip.IsLoopback()
}

func validateWebEndpoint(raw, path string, required bool) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		if required {
			return "", fmt.Errorf("%s is required", path)
		}
		return "", nil
	}
	if hasControlChars(raw) || strings.ContainsAny(raw, " \t\r\n") {
		return "", fmt.Errorf("%s contains invalid characters", path)
	}
	if len(raw) > 2048 {
		return "", fmt.Errorf("%s must be at most 2048 bytes", path)
	}
	u, err := url.Parse(raw)
	if err != nil {
		return "", fmt.Errorf("%s: %w", path, err)
	}
	if u.Host == "" || u.Opaque != "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" {
		return "", fmt.Errorf("%s must be a base URL without query, fragment, or userinfo", path)
	}
	switch u.Scheme {
	case "https":
	case "http":
		if !isLoopbackHost(u.Hostname()) {
			return "", fmt.Errorf("%s must use https (http is allowed only for loopback)", path)
		}
	default:
		return "", fmt.Errorf("%s must use https", path)
	}
	return strings.TrimRight(raw, "/"), nil
}

func validateWebConfig(w *WebConfig) error {
	if w == nil {
		return nil
	}
	if w.Search != nil {
		s := w.Search
		s.Provider = strings.TrimSpace(s.Provider)
		if !webSearchProviders[s.Provider] {
			return errors.New("web.search.provider must be one of brave, tavily, searxng")
		}
		s.APIKey = strings.TrimSpace(s.APIKey)
		if len(s.APIKey) > 4096 {
			return errors.New("web.search.apiKey must be at most 4096 bytes")
		}
		if hasControlChars(s.APIKey) {
			return errors.New("web.search.apiKey contains invalid characters")
		}
		if s.APIKey != "" && strings.HasPrefix(s.APIKey, "${") && !envRefPattern.MatchString(s.APIKey) {
			return errors.New("web.search.apiKey environment reference must be ${NAME}")
		}
		endpoint, err := validateWebEndpoint(s.Endpoint, "web.search.endpoint", s.Provider == "searxng")
		if err != nil {
			return err
		}
		s.Endpoint = endpoint
		if s.Provider != "searxng" && s.APIKey == "" {
			return fmt.Errorf("web.search.apiKey is required for provider %s", s.Provider)
		}
	}
	if w.Fetch != nil && !w.Fetch.Enabled {
		// An explicit disabled block is valid and simply exposes no fetch tool.
	}
	return nil
}

// SearchEnabled reports whether a usable search configuration block exists.
func (w *WebConfig) SearchEnabled() bool {
	return w != nil && w.Search != nil && w.Search.Provider != "" && webSearchProviders[w.Search.Provider]
}

// FetchEnabled reports whether web_fetch is enabled.
func (w *WebConfig) FetchEnabled() bool {
	return w != nil && w.Fetch != nil && w.Fetch.Enabled
}

// ResolveAPIKey resolves a plaintext key or ${VAR} reference without logging
// it. An unset environment variable yields "" so callers return a bounded
// configuration error rather than leaking or guessing a secret.
func (s *WebSearchConfig) ResolveAPIKey() string {
	if s == nil {
		return ""
	}
	raw := strings.TrimSpace(s.APIKey)
	if m := envRefPattern.FindStringSubmatch(raw); m != nil {
		return strings.TrimSpace(os.Getenv(m[1]))
	}
	return raw
}

// CopyWebConfig returns a deep copy safe for immutable runtime settings.
func CopyWebConfig(w *WebConfig) *WebConfig {
	if w == nil {
		return nil
	}
	out := &WebConfig{}
	if w.Search != nil {
		s := *w.Search
		out.Search = &s
	}
	if w.Fetch != nil {
		f := *w.Fetch
		out.Fetch = &f
	}
	return out
}
