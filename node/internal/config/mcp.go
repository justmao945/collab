package config

import (
	"fmt"
	"net"
	"net/url"
	"path/filepath"
	"regexp"
	"strings"
)

const (
	MaxMCPServers       = 16
	MaxMCPTierServers   = 8
	MinMCPTimeoutMs     = 1000
	MaxMCPTimeoutMs     = 600000
	DefaultMCPTimeoutMs = 120000
	MaxMCPCommandBytes  = 4096
	MaxMCPArgsTotal     = 16 << 10
	MaxMCPEnvEntries    = 64
	MaxMCPHeaderEntries = 32
	MaxMCPValueBytes    = 8 << 10
	MaxMCPURLBytes      = 2048
)

var (
	mcpIDPattern      = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,31}$`)
	mcpEnvNamePattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	httpTokenPattern  = regexp.MustCompile(`^[!#$%&'*+\-.^_` + "`" + `|~0-9A-Za-z]+$`)
)

// MCPConfig is the optional desktop-authored "mcp" block.
type MCPConfig struct {
	Servers []MCPServerConfig `json:"servers"`
}

// MCPServerConfig is one strict MCP server definition. Enabled and TimeoutMs
// are normalized to non-nil defaults during validation.
type MCPServerConfig struct {
	ID        string            `json:"id"`
	Type      string            `json:"type"`
	Command   string            `json:"command,omitempty"`
	Args      []string          `json:"args,omitempty"`
	Env       map[string]string `json:"env,omitempty"`
	Cwd       string            `json:"cwd,omitempty"`
	URL       string            `json:"url,omitempty"`
	Headers   map[string]string `json:"headers,omitempty"`
	Enabled   *bool             `json:"enabled,omitempty"`
	TimeoutMs *int              `json:"timeoutMs,omitempty"`
}

// IsEnabled reports whether this server is enabled (default true).
func (s MCPServerConfig) IsEnabled() bool {
	return s.Enabled == nil || *s.Enabled
}

// TimeoutMillis returns the effective per-request timeout in milliseconds.
func (s MCPServerConfig) TimeoutMillis() int {
	if s.TimeoutMs == nil || *s.TimeoutMs <= 0 {
		return DefaultMCPTimeoutMs
	}
	return *s.TimeoutMs
}

// CopyMCPConfig returns a deep copy of an optional MCPConfig.
func CopyMCPConfig(c *MCPConfig) *MCPConfig {
	if c == nil {
		return nil
	}
	out := &MCPConfig{Servers: make([]MCPServerConfig, 0, len(c.Servers))}
	for _, s := range c.Servers {
		cp := s
		cp.Args = append([]string(nil), s.Args...)
		cp.Env = copyStringMap(s.Env)
		cp.Headers = copyStringMap(s.Headers)
		if s.Enabled != nil {
			v := *s.Enabled
			cp.Enabled = &v
		}
		if s.TimeoutMs != nil {
			v := *s.TimeoutMs
			cp.TimeoutMs = &v
		}
		out.Servers = append(out.Servers, cp)
	}
	return out
}

func copyStringMap(in map[string]string) map[string]string {
	if in == nil {
		return nil
	}
	out := make(map[string]string, len(in))
	for k, v := range in {
		out[k] = v
	}
	return out
}

func validateMCPConfig(c *MCPConfig) error {
	if c == nil {
		return nil
	}
	if len(c.Servers) > MaxMCPServers {
		return fmt.Errorf("mcp.servers must contain at most %d servers", MaxMCPServers)
	}
	seen := make(map[string]bool, len(c.Servers))
	for i := range c.Servers {
		s := &c.Servers[i]
		path := fmt.Sprintf("mcp.servers[%d]", i)
		if !mcpIDPattern.MatchString(s.ID) {
			return fmt.Errorf("%s.id is invalid", path)
		}
		if seen[s.ID] {
			return fmt.Errorf("duplicate mcp server id %q", s.ID)
		}
		seen[s.ID] = true
		if s.Type != "stdio" && s.Type != "http" {
			return fmt.Errorf("%s.type must be \"stdio\" or \"http\"", path)
		}
		if s.Enabled == nil {
			v := true
			s.Enabled = &v
		}
		if s.TimeoutMs == nil {
			v := DefaultMCPTimeoutMs
			s.TimeoutMs = &v
		} else if *s.TimeoutMs < MinMCPTimeoutMs || *s.TimeoutMs > MaxMCPTimeoutMs {
			return fmt.Errorf("%s.timeoutMs must be between %d and %d", path, MinMCPTimeoutMs, MaxMCPTimeoutMs)
		}
		if s.Type == "stdio" {
			if err := validateMCPStdio(s, path); err != nil {
				return err
			}
			continue
		}
		if err := validateMCPHTTP(s, path); err != nil {
			return err
		}
	}
	return nil
}

func validateMCPStdio(s *MCPServerConfig, path string) error {
	if s.URL != "" || s.Headers != nil {
		return fmt.Errorf("%s: url and headers are not allowed for stdio servers", path)
	}
	if strings.ContainsRune(s.Command, 0) || strings.TrimSpace(s.Command) == "" {
		return fmt.Errorf("%s.command is required and must not contain NUL", path)
	}
	if len(s.Command) > MaxMCPCommandBytes {
		return fmt.Errorf("%s.command must be at most %d bytes", path, MaxMCPCommandBytes)
	}
	if len(s.Args) > 64 {
		return fmt.Errorf("%s.args must contain at most 64 entries", path)
	}
	total := 0
	for i, arg := range s.Args {
		if len(arg) > MaxMCPCommandBytes || strings.ContainsRune(arg, 0) {
			return fmt.Errorf("%s.args[%d] is invalid", path, i)
		}
		total += len(arg)
	}
	if total > MaxMCPArgsTotal {
		return fmt.Errorf("%s.args total size must be at most %d bytes", path, MaxMCPArgsTotal)
	}
	if len(s.Env) > MaxMCPEnvEntries {
		return fmt.Errorf("%s.env must contain at most %d entries", path, MaxMCPEnvEntries)
	}
	for name, value := range s.Env {
		if !mcpEnvNamePattern.MatchString(name) {
			return fmt.Errorf("%s.env contains invalid name %q", path, name)
		}
		if len(value) > MaxMCPValueBytes || strings.ContainsRune(value, 0) {
			return fmt.Errorf("%s.env[%s] is invalid", path, name)
		}
	}
	if s.Cwd != "" {
		if strings.ContainsRune(s.Cwd, 0) || (!filepath.IsAbs(s.Cwd) && !strings.Contains(s.Cwd, "${")) {
			return fmt.Errorf("%s.cwd must be an absolute path", path)
		}
		if !strings.Contains(s.Cwd, "${") {
			s.Cwd = filepath.Clean(s.Cwd)
		}
	}
	return nil
}

func hasTemplatePlaceholder(s string) bool { return strings.Contains(s, "${") }

var hopByHopHeaders = map[string]bool{
	"connection":          true,
	"keep-alive":          true,
	"proxy-authenticate":  true,
	"proxy-authorization": true,
	"te":                  true,
	"trailer":             true,
	"transfer-encoding":   true,
	"upgrade":             true,
	"host":                true,
	"content-length":      true,
	"proxy-connection":    true,
}

func validateMCPHTTP(s *MCPServerConfig, path string) error {
	if s.Command != "" || s.Args != nil || s.Env != nil || s.Cwd != "" {
		return fmt.Errorf("%s: command, args, env, and cwd are not allowed for http servers", path)
	}
	if s.URL == "" || len(s.URL) > MaxMCPURLBytes || strings.ContainsRune(s.URL, 0) {
		return fmt.Errorf("%s.url is required and must be at most %d bytes", path, MaxMCPURLBytes)
	}
	if strings.Contains(s.URL, "#") {
		return fmt.Errorf("%s.url must not contain a fragment", path)
	}
	if hasTemplatePlaceholder(s.URL) {
		if !strings.Contains(s.URL, "://") {
			return validateMCPHTTPHeaders(s, path)
		}
		sanitized := sanitizeTemplateForValidation(s.URL)
		u, err := url.Parse(sanitized)
		if err != nil || u.Host == "" || u.Hostname() == "" {
			return fmt.Errorf("%s.url is invalid", path)
		}
		if u.User != nil || u.Fragment != "" {
			return fmt.Errorf("%s.url is invalid", path)
		}
		switch u.Scheme {
		case "https":
		case "http":
			if !isLoopbackMCPHost(u.Hostname()) {
				return fmt.Errorf("%s.url must use https unless the host is loopback", path)
			}
		default:
			return fmt.Errorf("%s.url must use https", path)
		}
		return validateMCPHTTPHeaders(s, path)
	}
	u, err := url.Parse(s.URL)
	if err != nil || u.Host == "" || u.Hostname() == "" {
		return fmt.Errorf("%s.url is invalid", path)
	}
	if u.User != nil {
		return fmt.Errorf("%s.url must not contain userinfo", path)
	}
	if u.Fragment != "" || strings.Contains(s.URL, "#") {
		return fmt.Errorf("%s.url must not contain a fragment", path)
	}
	switch u.Scheme {
	case "https":
	case "http":
		if !isLoopbackMCPHost(u.Hostname()) {
			return fmt.Errorf("%s.url must use https unless the host is loopback", path)
		}
	default:
		return fmt.Errorf("%s.url must use https", path)
	}
	return validateMCPHTTPHeaders(s, path)
}

func isLoopbackMCPHost(host string) bool {
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func sanitizeTemplateForValidation(raw string) string {
	var b strings.Builder
	for i := 0; i < len(raw); {
		if raw[i] == '$' && i+1 < len(raw) {
			if raw[i+1] == '$' {
				b.WriteByte('$')
				i += 2
				continue
			}
			if raw[i+1] == '{' {
				end := strings.IndexByte(raw[i+2:], '}')
				if end < 0 {
					b.WriteByte('x')
					break
				}
				b.WriteByte('x')
				i += 2 + end + 1
				continue
			}
		}
		b.WriteByte(raw[i])
		i++
	}
	return b.String()
}

func validateMCPHTTPHeaders(s *MCPServerConfig, path string) error {
	if len(s.Headers) > MaxMCPHeaderEntries {
		return fmt.Errorf("%s.headers must contain at most %d entries", path, MaxMCPHeaderEntries)
	}
	seenHeaders := make(map[string]bool, len(s.Headers))
	for name, value := range s.Headers {
		if !httpTokenPattern.MatchString(name) {
			return fmt.Errorf("%s.headers contains invalid name %q", path, name)
		}
		lower := strings.ToLower(name)
		if seenHeaders[lower] {
			return fmt.Errorf("%s.headers contains duplicate header %q", path, name)
		}
		seenHeaders[lower] = true
		if hopByHopHeaders[lower] {
			return fmt.Errorf("%s.headers contains forbidden header %q", path, name)
		}
		if len(value) > MaxMCPValueBytes || strings.ContainsAny(value, "\r\n\x00") {
			return fmt.Errorf("%s.headers[%s] is invalid", path, name)
		}
	}
	return nil
}

// ValidateMCPTierAllowlist validates an agents.builtin.<tier>.mcp list.
func ValidateMCPTierAllowlist(path string, ids []string, defined map[string]bool) error {
	if len(ids) > MaxMCPTierServers {
		return fmt.Errorf("%s must contain at most %d servers", path, MaxMCPTierServers)
	}
	seen := make(map[string]bool, len(ids))
	for _, id := range ids {
		if !mcpIDPattern.MatchString(id) {
			return fmt.Errorf("%s contains invalid server id %q", path, id)
		}
		if !defined[id] {
			return fmt.Errorf("%s references undefined MCP server %q", path, id)
		}
		if seen[id] {
			return fmt.Errorf("%s lists duplicate MCP server %q", path, id)
		}
		seen[id] = true
	}
	return nil
}

// MCPDefinedIDs returns the set of configured MCP server ids.
func MCPDefinedIDs(c *MCPConfig) map[string]bool {
	out := map[string]bool{}
	if c == nil {
		return out
	}
	for _, s := range c.Servers {
		out[s.ID] = true
	}
	return out
}

// BuiltinTierMCP returns a copy of the configured MCP allowlist for a native
// built-in tier, or nil when not configured.
func BuiltinTierMCP(c *AgentsConfig, tier string) []string {
	if c == nil || c.Builtin == nil {
		return nil
	}
	var raw []string
	switch tier {
	case "small":
		raw = c.Builtin.Small.MCP
	case "good":
		raw = c.Builtin.Good.MCP
	case "slow":
		raw = c.Builtin.Slow.MCP
	default:
		return nil
	}
	if len(raw) == 0 {
		return nil
	}
	return append([]string(nil), raw...)
}
