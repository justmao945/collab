package config

import (
	"errors"
	"fmt"
	"os/exec"
	"strings"
)

// MaxConcurrentOmpWorkers is the fixed cap on queued/running omp Workers.
const MaxConcurrentOmpWorkers = 4

// OmpConfig is the optional desktop-authored "omp" block. All fields are
// optional; an absent block or empty path means the default "omp" on PATH.
type OmpConfig struct {
	Path     string `json:"path,omitempty"`
	Model    string `json:"model,omitempty"`
	Thinking string `json:"thinking,omitempty"`
}

var ompThinkingLevels = map[string]bool{
	"": true, "off": true, "minimal": true, "low": true, "medium": true,
	"high": true, "xhigh": true, "max": true, "persistent": true, "auto": true,
}

func hasControlChars(s string) bool {
	for i := range len(s) {
		if s[i] < 0x20 || s[i] == 0x7f {
			return true
		}
	}
	return false
}

func validateOmpConfig(c *OmpConfig) error {
	if c == nil {
		return nil
	}
	fields := []struct {
		name  string
		value *string
	}{
		{"path", &c.Path},
		{"model", &c.Model},
		{"thinking", &c.Thinking},
	}
	for _, field := range fields {
		raw := *field.value
		if len(raw) > 1024 {
			return fmt.Errorf("omp.%s must be at most 1024 bytes", field.name)
		}
		if hasControlChars(raw) {
			return fmt.Errorf("omp.%s contains invalid characters", field.name)
		}
		*field.value = strings.TrimSpace(raw)
	}
	if c.Path == "" {
		c.Path = "omp"
	}
	if !ompThinkingLevels[c.Thinking] {
		return errors.New("omp.thinking must be one of off, minimal, low, medium, high, xhigh, max, persistent, auto, or empty")
	}
	return nil
}

// OmpBinaryPath returns the configured omp binary path or the "omp" default.
func OmpBinaryPath(c *OmpConfig) string {
	if c != nil {
		if p := strings.TrimSpace(c.Path); p != "" {
			return p
		}
	}
	return "omp"
}

// ResolveOmpBinary resolves the configured omp binary through PATH when the
// path has no separator, or verifies the explicitly configured executable.
func ResolveOmpBinary(c *OmpConfig) (string, error) {
	path, err := exec.LookPath(OmpBinaryPath(c))
	if err != nil {
		return "", fmt.Errorf("omp binary: %w", err)
	}
	return path, nil
}

// OmpModel returns the configured default model, if any.
func OmpModel(c *OmpConfig) string {
	if c == nil {
		return ""
	}
	return strings.TrimSpace(c.Model)
}

// OmpThinking returns the configured default thinking level, if any.
func OmpThinking(c *OmpConfig) string {
	if c == nil {
		return ""
	}
	return strings.TrimSpace(c.Thinking)
}
