package mcp

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"collab/node/internal/redact"
)

func (m *Manager) recordFailure(st *serverState, phase string, err error, redactor *Redactor) {
	st.mu.Lock()
	st.cooldownUntil = m.now().Add(mcpCooldown)
	st.lastPhase = phase
	st.mu.Unlock()
	detail := "unknown error"
	if err != nil {
		detail = err.Error()
	}
	if redactor != nil {
		detail = redactor.Apply(detail)
	}
	detail = redact.Error(errors.New(detail))
	m.logf("warning", "mcp", fmt.Sprintf("server %s %s failed: %s", st.cfg.ID, phase, detail))
}

func (m *Manager) prepareStdioCwd(id, raw string) (string, error) {
	if raw != "" {
		if !filepath.IsAbs(raw) {
			return "", errors.New("resolved cwd must be absolute")
		}
		clean := filepath.Clean(raw)
		info, err := os.Stat(clean)
		if err != nil || !info.IsDir() {
			return "", errors.New("resolved cwd is not a directory")
		}
		return clean, nil
	}
	if strings.TrimSpace(m.dataDir) == "" {
		return "", errors.New("dataDir is unavailable for MCP working directories")
	}
	base := filepath.Join(m.dataDir, "mcp")
	if err := ensureRealMCPDir(base); err != nil {
		return "", err
	}
	dir := filepath.Join(base, id)
	if err := ensureRealMCPDir(dir); err != nil {
		return "", err
	}
	return dir, nil
}

func ensureRealMCPDir(path string) error {
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return errors.New("MCP working directory is not a real directory")
		}
		return os.Chmod(path, 0o700)
	} else if !errors.Is(err, os.ErrNotExist) {
		return errors.New("MCP working directory is unavailable")
	}
	if err := os.Mkdir(path, 0o700); err != nil {
		return errors.New("cannot create MCP working directory")
	}
	return os.Chmod(path, 0o700)
}
