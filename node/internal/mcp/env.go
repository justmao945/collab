package mcp

import (
	"os"
	"sort"
	"strings"
)

const defaultChildPath = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

// BaseChildEnvironment returns the same allowlisted base environment used for
// omp children; Node provider keys and other internal secrets never enter it.
func BaseChildEnvironment() []string {
	allowed := map[string]bool{
		"HOME": true, "USER": true, "LOGNAME": true, "PATH": true, "SHELL": true,
		"LANG": true, "TMPDIR": true,
		"HTTP_PROXY": true, "HTTPS_PROXY": true, "NO_PROXY": true,
	}
	for name := range map[string]bool{
		"home": true, "user": true, "logname": true, "path": true, "shell": true,
		"lang": true, "tmpdir": true, "http_proxy": true, "https_proxy": true, "no_proxy": true,
	} {
		allowed[name] = true
	}
	out := make([]string, 0, 24)
	hasPath := false
	for _, kv := range os.Environ() {
		name, _, ok := strings.Cut(kv, "=")
		if !ok || name == "TERM" || name == "term" {
			continue
		}
		lower := strings.ToLower(name)
		ok = allowed[name] || allowed[lower] ||
			strings.HasPrefix(name, "LC_") || strings.HasPrefix(lower, "lc_") ||
			strings.HasPrefix(name, "XDG_") || strings.HasPrefix(lower, "xdg_")
		if !ok {
			continue
		}
		if name == "PATH" || name == "path" {
			hasPath = true
		}
		out = append(out, kv)
	}
	if !hasPath {
		out = append(out, "PATH="+defaultChildPath)
	}
	out = append(out, "TERM=dumb")
	return out
}

// ChildEnvironment adds explicit resolved env entries to the allowlisted base
// environment. Explicit entries override base entries by exact name.
func ChildEnvironment(extra map[string]string) []string {
	base := BaseChildEnvironment()
	if len(extra) == 0 {
		return base
	}
	values := make(map[string]string, len(base)+len(extra))
	order := make([]string, 0, len(base)+len(extra))
	for _, kv := range base {
		name, val, ok := strings.Cut(kv, "=")
		if !ok {
			continue
		}
		if _, seen := values[name]; !seen {
			order = append(order, name)
		}
		values[name] = val
	}
	extraNames := make([]string, 0, len(extra))
	for name := range extra {
		extraNames = append(extraNames, name)
	}
	sort.Strings(extraNames)
	for _, name := range extraNames {
		if _, seen := values[name]; !seen {
			order = append(order, name)
		}
		values[name] = extra[name]
	}
	out := make([]string, 0, len(order))
	for _, name := range order {
		out = append(out, name+"="+values[name])
	}
	return out
}
