package api

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"unicode/utf8"

	"collab/node/internal/config"
)

type readRequest struct {
	ProjectID string `json:"projectId"`
	Path      string `json:"path"`
	Offset    int    `json:"offset"`
	Limit     int    `json:"limit"`
}

type directoryEntry struct {
	Name      string `json:"name"`
	Directory bool   `json:"directory"`
}

type directoryResult struct {
	Kind    string           `json:"kind"`
	Entries []directoryEntry `json:"entries"`
}

type fileResult struct {
	Kind      string `json:"kind"`
	Content   string `json:"content"`
	Truncated bool   `json:"truncated"`
}

type readError struct {
	Status  int
	Code    string
	Message string
}

func (e *readError) Error() string { return e.Code + ": " + e.Message }

func readProjectFile(root, forbiddenDataDir, rel string, offset, limit int, maxBytes int64, maxLines int, maxFileBytes int64, maxDirEntries int) (any, *readError) {
	if offset < 0 || limit < 0 {
		return nil, &readError{400, "invalid_request", "offset and limit must be non-negative"}
	}
	if strings.ContainsRune(rel, 0) {
		return nil, &readError{400, "invalid_request", "path contains NUL"}
	}
	if filepath.IsAbs(rel) {
		return nil, &readError{403, "path_outside_root", "absolute paths are not allowed"}
	}
	clean := filepath.Clean(rel)
	if clean == ".." || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return nil, &readError{403, "path_outside_root", "path escapes the project root"}
	}
	joined := filepath.Join(root, clean)
	checkRel, err := filepath.Rel(root, joined)
	if err != nil || checkRel == ".." || strings.HasPrefix(checkRel, ".."+string(filepath.Separator)) {
		return nil, &readError{403, "path_outside_root", "path escapes the project root"}
	}
	resolved, err := filepath.EvalSymlinks(joined)
	if err == nil && forbiddenDataDir != "" {
		// Defense in depth: no resolved target may overlap the Node dataDir,
		// which contains plaintext config/provider keys and runtime state.
		if config.PathsOverlap(filepath.Clean(resolved), filepath.Clean(forbiddenDataDir)) {
			return nil, &readError{403, "path_outside_root", "path resolves into Node runtime data"}
		}
	}
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			if info, lerr := os.Lstat(joined); lerr == nil && info.Mode()&os.ModeSymlink != 0 {
				return nil, &readError{403, "path_outside_root", "symlink target cannot be resolved inside the project"}
			}
			return nil, &readError{404, "not_found", "path not found"}
		}
		return nil, &readError{403, "path_outside_root", "path cannot be resolved safely inside the project"}
	}
	insideRel, err := filepath.Rel(root, resolved)
	if err != nil || insideRel == ".." || strings.HasPrefix(insideRel, ".."+string(filepath.Separator)) || filepath.IsAbs(insideRel) {
		return nil, &readError{403, "path_outside_root", "symlink resolves outside the project root"}
	}
	info, err := os.Stat(resolved)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, &readError{404, "not_found", "path not found"}
		}
		return nil, &readError{500, "internal_error", "cannot stat path"}
	}
	if info.IsDir() {
		dirLimit := limit
		if dirLimit <= 0 || dirLimit > maxDirEntries {
			dirLimit = maxDirEntries
		}
		return listDirectory(resolved, offset, dirLimit)
	}
	if !info.Mode().IsRegular() {
		return nil, &readError{400, "unsupported_file_type", "only regular files and directories can be read"}
	}
	return readTextFile(resolved, info.Size(), offset, limit, maxBytes, maxLines, maxFileBytes)
}

func listDirectory(dir string, offset, maxEntries int) (any, *readError) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		if errors.Is(err, os.ErrPermission) {
			return nil, &readError{403, "permission_denied", "directory is not readable"}
		}
		return nil, &readError{500, "internal_error", "cannot read directory"}
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Name() < entries[j].Name() })
	total := len(entries)
	if offset > total {
		offset = total
	}
	remaining := total - offset
	if maxEntries > 0 && remaining > maxEntries {
		remaining = maxEntries
	}
	out := make([]directoryEntry, 0, remaining)
	for _, e := range entries[offset:] {
		if maxEntries > 0 && len(out) >= maxEntries {
			break
		}
		out = append(out, directoryEntry{Name: e.Name(), Directory: e.IsDir()})
	}
	return directoryResult{Kind: "directory", Entries: out}, nil
}

func readTextFile(path string, size int64, offset, limit int, maxBytes int64, maxLines int, maxFileBytes int64) (any, *readError) {
	if size > maxFileBytes {
		return nil, &readError{413, "file_too_large", "file exceeds the configured read file size cap"}
	}
	f, err := os.Open(path)
	if err != nil {
		if errors.Is(err, os.ErrPermission) {
			return nil, &readError{403, "permission_denied", "file is not readable"}
		}
		return nil, &readError{404, "not_found", "file not found"}
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxFileBytes+1))
	if err != nil {
		return nil, &readError{500, "internal_error", "cannot read file"}
	}
	if int64(len(data)) > maxFileBytes {
		return nil, &readError{413, "file_too_large", "file exceeds the configured read file size cap"}
	}
	if bytes.IndexByte(data, 0) >= 0 || !utf8.Valid(data) {
		return nil, &readError{415, "not_text", "file is not valid UTF-8 text"}
	}
	lines := splitLines(string(data))
	totalLines := len(lines)
	if offset >= totalLines {
		return fileResult{Kind: "file", Content: "", Truncated: false}, nil
	}
	if limit <= 0 || limit > maxLines {
		limit = maxLines
	}
	var b strings.Builder
	truncated := false
	taken := 0
	for _, line := range lines[offset:] {
		if taken >= limit {
			truncated = true
			break
		}
		if int64(b.Len()+len(line)) > maxBytes {
			remain := int(maxBytes) - b.Len()
			if remain > 0 {
				b.WriteString(truncateUTF8(line, remain))
			}
			truncated = true
			break
		}
		b.WriteString(line)
		taken++
	}
	if offset+taken < totalLines {
		truncated = true
	}
	return fileResult{Kind: "file", Content: b.String(), Truncated: truncated}, nil
}

func splitLines(s string) []string {
	if s == "" {
		return nil
	}
	var lines []string
	start := 0
	for i := 0; i < len(s); i++ {
		if s[i] == '\n' {
			lines = append(lines, s[start:i+1])
			start = i + 1
		}
	}
	if start < len(s) {
		lines = append(lines, s[start:])
	}
	return lines
}

func truncateUTF8(s string, max int) string {
	if len(s) <= max {
		return s
	}
	if max <= 0 {
		return ""
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}
