package api

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"collab/node/internal/store"
)

const (
	projectSearchDefaultResults = 50
	projectSearchMaxResults     = 200
	projectSearchMaxQueryBytes  = 512
	projectSearchMaxFiles       = 200000
	projectSearchDeadline       = 10 * time.Second
	projectSearchPreviewChars   = 200
	projectSearchMaxIgnoreBytes = 256 << 10
	projectSearchMaxLineBytes   = 1024 * 1024
)

type projectSearchRequest struct {
	ProjectID  string `json:"projectId"`
	Query      string `json:"query"`
	Glob       string `json:"glob"`
	MaxResults int    `json:"maxResults"`
}

type searchGrepMatch struct {
	Path    string `json:"path"`
	Line    int    `json:"line"`
	Column  int    `json:"column"`
	Preview string `json:"preview"`
}

type searchGlobMatch struct {
	Path string `json:"path"`
}

// handleProjectSearch serves literal-substring project text search.
func (s *Node) handleProjectSearch(w http.ResponseWriter, r *http.Request) {
	req, root, ok := s.decodeTextSearchRequest(w, r, "project_search")
	if !ok {
		return
	}
	defer root.Close()
	query := regexp.QuoteMeta(req.Query)
	compiled, err := regexp.Compile(query)
	if err != nil {
		writeError(w, 400, "invalid_request", "query is not valid text")
		return
	}
	globFilter, err := validateOptionalGlob(req.Glob)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	maxResults, maxFileBytes := normalizeSearchLimits(s, req.MaxResults)
	matches, truncated, exceeded := runProjectSearch(root, compiled, globFilter, maxResults, maxFileBytes)
	status := 200
	if exceeded {
		status = 413
	}
	writeJSON(w, status, map[string]any{"matches": matches, "truncated": truncated})
}

func (s *Node) decodeTextSearchRequest(w http.ResponseWriter, r *http.Request, _ string) (projectSearchRequest, *os.Root, bool) {
	var req projectSearchRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return req, nil, false
	}
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	if req.ProjectID == "" {
		writeError(w, 400, "invalid_request", "projectId is required")
		return req, nil, false
	}
	if req.Query == "" || len(req.Query) > projectSearchMaxQueryBytes {
		writeError(w, 400, "invalid_request", "query is required (max 512 bytes)")
		return req, nil, false
	}
	if len(req.Glob) > projectSearchMaxQueryBytes {
		writeError(w, 400, "invalid_request", "glob exceeds 512 bytes")
		return req, nil, false
	}
	if req.MaxResults < 0 || req.MaxResults > projectSearchMaxResults {
		writeError(w, 400, "invalid_request", "maxResults must be 1-200")
		return req, nil, false
	}
	project, err := s.st.GetProject(req.ProjectID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "project_not_found", "project not found")
		return req, nil, false
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return req, nil, false
	}
	root, err := os.OpenRoot(project.Root)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to open project root")
		return req, nil, false
	}
	return req, root, true
}

func validateOptionalGlob(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	return validateSearchGlob(raw)
}

func normalizeSearchLimits(s *Node, requested int) (int, int64) {
	maxResults := requested
	if maxResults == 0 {
		maxResults = projectSearchDefaultResults
	}
	maxFileBytes := s.limits().MaxReadFileBytes
	if maxFileBytes <= 0 {
		maxFileBytes = 4 << 20
	}
	return maxResults, maxFileBytes
}

func runProjectSearch(root *os.Root, re *regexp.Regexp, globFilter string, maxResults int, maxFileBytes int64) ([]any, bool, bool) {
	ctx, cancel := context.WithTimeout(context.Background(), projectSearchDeadline)
	defer cancel()
	rules := loadIgnoreRules(root)
	matches := make([]any, 0)
	truncated := false
	exceeded := false
	visited := 0
	_ = fs.WalkDir(root.FS(), ".", func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			if d != nil && d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if ctx.Err() != nil {
			exceeded = true
			return fs.SkipAll
		}
		if p == "." {
			return nil
		}
		if d.Name() == ".git" {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if ignoredByGitignore(rules, p, d.IsDir()) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		visited++
		if visited > projectSearchMaxFiles {
			exceeded = true
			return fs.SkipAll
		}
		if d.IsDir() || !d.Type().IsRegular() {
			return nil
		}
		if globFilter != "" && !matchSearchGlob(globFilter, p) && !matchSearchGlob(globFilter, path.Base(p)) {
			return nil
		}
		remaining := maxResults - len(matches)
		found, budget, _ := grepSearchFile(ctx, root, p, re, remaining+1, maxFileBytes)
		if budget {
			exceeded = true
			return fs.SkipAll
		}
		if len(found) > remaining {
			truncated = true
			found = found[:remaining]
		}
		for _, m := range found {
			matches = append(matches, m)
		}
		if truncated {
			return fs.SkipAll
		}
		return nil
	})
	return matches, truncated, exceeded
}

func runProjectGlob(root *os.Root, pattern string, maxResults int) ([]any, bool, bool) {
	ctx, cancel := context.WithTimeout(context.Background(), projectSearchDeadline)
	defer cancel()
	rules := loadIgnoreRules(root)
	matches := make([]any, 0)
	truncated := false
	exceeded := false
	visited := 0
	_ = fs.WalkDir(root.FS(), ".", func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			if d != nil && d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if ctx.Err() != nil {
			exceeded = true
			return fs.SkipAll
		}
		if p == "." {
			return nil
		}
		if d.Name() == ".git" {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if ignoredByGitignore(rules, p, d.IsDir()) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		visited++
		if visited > projectSearchMaxFiles {
			exceeded = true
			return fs.SkipAll
		}
		if !matchSearchGlob(pattern, p) {
			return nil
		}
		if len(matches) >= maxResults {
			truncated = true
			return fs.SkipAll
		}
		matches = append(matches, searchGlobMatch{Path: p})
		return nil
	})
	return matches, truncated, exceeded
}

func grepSearchFile(ctx context.Context, root *os.Root, rel string, re *regexp.Regexp, limit int, maxFileBytes int64) ([]searchGrepMatch, bool, bool) {
	f, err := root.Open(rel)
	if err != nil {
		return nil, false, false
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxFileBytes+1))
	if err != nil {
		return nil, ctx.Err() != nil, false
	}
	if int64(len(data)) > maxFileBytes {
		return nil, false, false
	}
	if bytes.IndexByte(data, 0) >= 0 || !utf8.Valid(data) {
		return nil, false, false
	}
	out := make([]searchGrepMatch, 0)
	scanner := bufio.NewScanner(bytes.NewReader(data))
	scanner.Buffer(make([]byte, 0, 64*1024), projectSearchMaxLineBytes)
	lineNo := 0
	for scanner.Scan() {
		if ctx.Err() != nil {
			return out, true, false
		}
		lineNo++
		line := scanner.Text()
		loc := re.FindStringIndex(line)
		if loc == nil {
			continue
		}
		if len(out) >= limit {
			return out, false, true
		}
		out = append(out, searchGrepMatch{
			Path:    rel,
			Line:    lineNo,
			Column:  utf8.RuneCountInString(line[:loc[0]]) + 1,
			Preview: truncatePreviewRunes(line, projectSearchPreviewChars),
		})
	}
	return out, false, false
}

func truncatePreviewRunes(s string, max int) string {
	if utf8.RuneCountInString(s) <= max {
		return s
	}
	count := 0
	for i := range s {
		if count == max {
			return s[:i]
		}
		count++
	}
	return s
}

type ignoreRule struct {
	pattern  string
	negate   bool
	dirOnly  bool
	anchored bool
}

func loadIgnoreRules(root *os.Root) []ignoreRule {
	info, err := root.Stat(".gitignore")
	if err != nil || !info.Mode().IsRegular() || info.Size() > projectSearchMaxIgnoreBytes {
		return nil
	}
	f, err := root.Open(".gitignore")
	if err != nil {
		return nil
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, projectSearchMaxIgnoreBytes))
	if err != nil {
		return nil
	}
	var rules []ignoreRule
	for _, raw := range strings.Split(string(data), "\n") {
		line := strings.TrimSuffix(raw, "\r")
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		rule := ignoreRule{}
		if strings.HasPrefix(line, "!") {
			rule.negate = true
			line = line[1:]
		} else if strings.HasPrefix(line, `\#`) || strings.HasPrefix(line, `\!`) {
			line = line[1:]
		}
		if strings.HasSuffix(line, "/") {
			rule.dirOnly = true
			line = strings.TrimSuffix(line, "/")
		}
		if strings.HasPrefix(line, "/") {
			rule.anchored = true
			line = strings.TrimPrefix(line, "/")
		}
		if line == "" {
			continue
		}
		rule.pattern = line
		rules = append(rules, rule)
	}
	return rules
}

func ignoredByGitignore(rules []ignoreRule, rel string, isDir bool) bool {
	ignored := false
	base := path.Base(rel)
	for _, rule := range rules {
		if rule.dirOnly && !isDir {
			continue
		}
		matched := false
		if rule.anchored || strings.Contains(rule.pattern, "/") {
			matched = matchSearchGlob(rule.pattern, rel)
		} else if ok, err := path.Match(rule.pattern, base); err == nil {
			matched = ok
		}
		if matched {
			ignored = !rule.negate
		}
	}
	return ignored
}

func validateSearchGlob(pattern string) (string, error) {
	if strings.ContainsRune(pattern, 0) {
		return "", errors.New("glob contains NUL")
	}
	pattern = strings.TrimSpace(strings.ReplaceAll(pattern, "\\", "/"))
	if pattern == "" {
		return "", errors.New("glob is required")
	}
	if strings.HasPrefix(pattern, "/") {
		return "", errors.New("absolute glob patterns are not allowed")
	}
	for _, part := range strings.Split(pattern, "/") {
		if part == ".." {
			return "", errors.New("glob pattern escapes the project root")
		}
		if part == "" || part == "." || part == "**" {
			continue
		}
		if _, err := path.Match(part, "x"); err != nil {
			return "", fmt.Errorf("invalid glob pattern: %w", err)
		}
	}
	return pattern, nil
}

// searchGlobMatch matches a slash-separated relative path against a glob
// pattern where "**" matches zero or more path segments (same semantics as the
// native glob tool).
func matchSearchGlob(pattern, name string) bool {
	p := strings.Split(strings.TrimPrefix(pattern, "./"), "/")
	n := strings.Split(name, "/")
	memo := map[[2]int]bool{}
	seen := map[[2]int]bool{}
	var rec func(int, int) bool
	rec = func(pi, ni int) bool {
		key := [2]int{pi, ni}
		if seen[key] {
			return memo[key]
		}
		seen[key] = true
		var result bool
		switch {
		case pi == len(p):
			result = ni == len(n)
		case p[pi] == "**":
			result = rec(pi+1, ni) || (ni < len(n) && rec(pi, ni+1))
		case ni == len(n):
			result = false
		default:
			ok, _ := path.Match(p[pi], n[ni])
			result = ok && rec(pi+1, ni+1)
		}
		memo[key] = result
		return result
	}
	return rec(0, 0)
}
