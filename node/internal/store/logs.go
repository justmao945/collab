package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/redact"
)

type logLine struct {
	Ts      string `json:"ts"`
	Level   string `json:"level"`
	Source  string `json:"source"`
	Message string `json:"message"`
}

var logNameLayout = "2006-01-02.jsonl"

func (s *Store) ensureLogsDir() error {
	_, err := ensureDataSubdir(s.dataDir, logsDirName)
	return err
}

// cleanupLogs removes date-named diagnostic logs older than the fixed 7-day
// retention window. It only removes regular files matching the strict name.
func (s *Store) cleanupLogs(now time.Time) {
	dir := filepath.Join(s.dataDir, logsDirName)
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	today := now.UTC().Truncate(24 * time.Hour)
	cutoff := today.AddDate(0, 0, -(config.LogRetentionDays - 1))
	for _, e := range entries {
		name := e.Name()
		if len(name) != len("2006-01-02.jsonl") || !strings.HasSuffix(name, ".jsonl") {
			continue
		}
		datePart := strings.TrimSuffix(name, ".jsonl")
		day, err := time.Parse("2006-01-02", datePart)
		if err != nil || day.UTC().Format("2006-01-02") != datePart {
			continue
		}
		if !day.UTC().Before(cutoff) {
			continue
		}
		full := filepath.Join(dir, name)
		info, err := os.Lstat(full)
		if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
			continue
		}
		_ = os.Remove(full)
	}
}

// AddLog appends one redacted diagnostic line to today's UTC file. Logs are
// non-authoritative and never contain secrets, prompts, context, tool output,
// results, or file paths.
func (s *Store) AddLog(level, source, message string) {
	s.logMu.Lock()
	defer s.logMu.Unlock()
	if err := s.ensureLogsDir(); err != nil {
		return
	}
	now := time.Now().UTC()
	s.cleanupLogs(now)
	name := now.Format(logNameLayout)
	path := filepath.Join(s.dataDir, logsDirName, name)
	msg := strings.Join(strings.Fields(redact.Message(message, 1000)), " ")
	line := logLine{Ts: now.Format(time.RFC3339Nano), Level: level, Source: source, Message: msg}
	raw, err := json.Marshal(line)
	if err != nil {
		return
	}
	raw = append(raw, '\n')
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_APPEND|syscall.O_NOFOLLOW, taskFileMode)
	if err != nil {
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return
	}
	if err := f.Chmod(taskFileMode); err != nil {
		return
	}
	_, _ = f.Write(raw)
}
