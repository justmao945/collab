package tools

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"unicode/utf8"
)

func (r *Registry) runRead(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path   string `json:"path"`
		Offset int    `json:"offset"`
		Limit  int    `json:"limit"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	name, err := cleanRelative(args.Path, false)
	if err != nil {
		return failure(err)
	}
	if args.Offset < 0 || args.Limit < 0 {
		return failure(errors.New("offset and limit must be positive"))
	}
	offset := args.Offset
	if offset == 0 {
		offset = 1
	}
	limit := args.Limit
	if limit == 0 || limit > r.limits.MaxReadLines {
		limit = r.limits.MaxReadLines
	}
	data, err := r.readFileLimited(name, r.limits.MaxReadFileBytes)
	if err != nil {
		return failure(err)
	}
	if err := validateText(data); err != nil {
		return failure(err)
	}
	lines := strings.Split(string(data), "\n")
	total := len(lines)
	if len(data) > 0 && strings.HasSuffix(string(data), "\n") {
		total--
	}
	if offset > total {
		return success(map[string]any{
			"path": filepath.ToSlash(name), "content": "", "offset": offset, "totalLines": total, "truncated": false,
		}, Outcome{})
	}
	var b strings.Builder
	truncated := false
	taken := 0
	for idx := offset - 1; idx < len(lines) && taken < limit; idx++ {
		if err := r.hasContext(ctx); err != nil {
			return failure(err)
		}
		line := lines[idx]
		if idx < len(lines)-1 || !strings.HasSuffix(string(data), "\n") {
			if idx < len(lines)-1 {
				line += "\n"
			}
		}
		if int64(b.Len()+len(line)) > r.limits.MaxReadBytes {
			remain := int(r.limits.MaxReadBytes) - b.Len()
			if remain > 0 {
				part, _ := truncateUTF8Bytes(line, remain)
				b.WriteString(part)
			}
			truncated = true
			break
		}
		b.WriteString(line)
		taken++
	}
	if offset-1+taken < total {
		truncated = true
	}
	return success(map[string]any{
		"path": filepath.ToSlash(name), "content": b.String(), "offset": offset, "totalLines": total, "truncated": truncated,
	}, Outcome{})
}

func (r *Registry) runList(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path string `json:"path"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	name, err := cleanRelative(args.Path, true)
	if err != nil {
		return failure(err)
	}
	info, err := r.root.Stat(name)
	if err != nil {
		return failure(err)
	}
	if !info.IsDir() {
		return failure(errors.New("path is not a directory"))
	}
	f, err := r.root.Open(name)
	if err != nil {
		return failure(err)
	}
	defer f.Close()
	entries, err := f.ReadDir(-1)
	if err != nil {
		return failure(err)
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Name() < entries[j].Name() })
	limit := r.limits.MaxDirectoryEntries
	truncated := len(entries) > limit
	if truncated {
		entries = entries[:limit]
	}
	out := make([]map[string]any, 0, len(entries))
	for _, e := range entries {
		if err := r.hasContext(ctx); err != nil {
			return failure(err)
		}
		kind := "file"
		if e.IsDir() {
			kind = "dir"
		} else if e.Type()&os.ModeSymlink != 0 {
			kind = "symlink"
		} else if !e.Type().IsRegular() {
			kind = "other"
		}
		out = append(out, map[string]any{"name": e.Name(), "kind": kind})
	}
	return success(map[string]any{
		"path": filepath.ToSlash(name), "entries": out, "truncated": truncated,
	}, Outcome{})
}

func (r *Registry) runEdit(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path       string `json:"path"`
		OldString  string `json:"old_string"`
		NewString  string `json:"new_string"`
		ReplaceAll bool   `json:"replace_all"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if args.OldString == "" {
		return failure(errors.New("old_string must not be empty"))
	}
	if len(args.OldString) > r.limits.MaxWriteBytes || len(args.NewString) > r.limits.MaxWriteBytes {
		return failure(errors.New("edit arguments exceed the content limit"))
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	name, err := cleanRelative(args.Path, false)
	if err != nil {
		return failure(err)
	}
	if info, err := r.root.Lstat(name); err == nil && info.Mode()&os.ModeSymlink != 0 {
		return failure(errors.New("refusing to edit a symlink"))
	}
	data, err := r.readFileLimited(name, int64(r.limits.MaxWriteBytes))
	if err != nil {
		return failure(err)
	}
	if err := validateText(data); err != nil {
		return failure(err)
	}
	content := string(data)
	count := strings.Count(content, args.OldString)
	if count == 0 {
		return failure(errors.New("old_string was not found"))
	}
	if count > 1 && !args.ReplaceAll {
		return failure(fmt.Errorf("old_string matches %d locations; add surrounding context or set replace_all", count))
	}
	next := strings.Replace(content, args.OldString, args.NewString, 1)
	if args.ReplaceAll {
		next = strings.ReplaceAll(content, args.OldString, args.NewString)
	}
	if len(next) > r.limits.MaxWriteBytes {
		return failure(errors.New("resulting file exceeds the write limit"))
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	info, err := r.root.Lstat(name)
	if err != nil {
		return failure(err)
	}
	if err := r.atomicWrite(name, []byte(next), info.Mode().Perm()); err != nil {
		return failure(err)
	}
	effects := Outcome{}
	if next != content {
		effects.ChangedPaths = []string{filepath.ToSlash(name)}
	}
	return success(map[string]any{
		"path": filepath.ToSlash(name), "replacements": count, "changed": next != content,
	}, effects)
}

func (r *Registry) runWrite(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path    string `json:"path"`
		Content string `json:"content"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if len(args.Content) > r.limits.MaxWriteBytes {
		return failure(fmt.Errorf("content exceeds the %d byte write limit", r.limits.MaxWriteBytes))
	}
	if !utf8.ValidString(args.Content) || strings.IndexByte(args.Content, 0) >= 0 {
		return failure(errors.New("content must be valid UTF-8 text"))
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	name, err := cleanRelative(args.Path, false)
	if err != nil {
		return failure(err)
	}
	perm := fs.FileMode(0o644)
	var old []byte
	var existed bool
	if info, err := r.root.Lstat(name); err == nil {
		existed = true
		if info.Mode()&os.ModeSymlink != 0 {
			return failure(errors.New("refusing to write through a symlink"))
		}
		if info.IsDir() {
			return failure(errors.New("destination is a directory"))
		}
		if !info.Mode().IsRegular() {
			return failure(errors.New("destination is not a regular file"))
		}
		perm = info.Mode().Perm()
		old, err = r.readFileLimited(name, int64(r.limits.MaxWriteBytes))
		if err != nil {
			return failure(err)
		}
	} else if !isNotExist(err) {
		return failure(err)
	}
	if err := r.atomicWrite(name, []byte(args.Content), perm); err != nil {
		return failure(err)
	}
	effects := Outcome{}
	if !existed || string(old) != args.Content {
		effects.ChangedPaths = []string{filepath.ToSlash(name)}
	}
	return success(map[string]any{
		"path": filepath.ToSlash(name), "bytes": len(args.Content), "created": !existed,
	}, effects)
}

func validateGlobPattern(pattern string) (string, error) {
	if strings.ContainsRune(pattern, 0) {
		return "", errors.New("pattern contains NUL")
	}
	pattern = strings.TrimSpace(strings.ReplaceAll(pattern, "\\", "/"))
	if pattern == "" {
		return "", errors.New("pattern is required")
	}
	if strings.HasPrefix(pattern, "/") {
		return "", errors.New("absolute glob patterns are not allowed")
	}
	parts := strings.Split(pattern, "/")
	for _, part := range parts {
		if part == ".." {
			return "", errors.New("glob pattern escapes the project root")
		}
		if part == "" || part == "." {
			continue
		}
		if part == "**" {
			continue
		}
		if _, err := path.Match(part, "x"); err != nil {
			return "", fmt.Errorf("invalid glob pattern: %w", err)
		}
	}
	return pattern, nil
}

func matchGlob(pattern, name string) bool {
	p := strings.Split(strings.TrimPrefix(pattern, "./"), "/")
	n := strings.Split(name, "/")
	// Memoized segment recursion; paths and patterns are bounded by walk limits.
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

func (r *Registry) runGlob(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Pattern string `json:"pattern"`
		Limit   int    `json:"limit"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if len(args.Pattern) > r.limits.MaxPatternBytes {
		return failure(errors.New("pattern exceeds the limit"))
	}
	pattern, err := validateGlobPattern(args.Pattern)
	if err != nil {
		return failure(err)
	}
	limit := args.Limit
	if limit <= 0 || limit > r.limits.MaxGlobResults {
		limit = r.limits.MaxGlobResults
	}
	matches := make([]string, 0)
	truncated := false
	visited := 0
	err = fs.WalkDir(r.root.FS(), ".", func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if err := r.hasContext(ctx); err != nil {
			return err
		}
		if p == "." {
			return nil
		}
		visited++
		if visited > maxWalkEntries {
			truncated = true
			return fs.SkipAll
		}
		if p == ".git" || strings.HasPrefix(p, ".git/") {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		if matchGlob(pattern, p) {
			if len(matches) >= limit {
				truncated = true
				return fs.SkipAll
			}
			matches = append(matches, p)
		}
		return nil
	})
	if err != nil && !errors.Is(err, context.Canceled) {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	sort.Strings(matches)
	return success(map[string]any{"matches": matches, "truncated": truncated}, Outcome{})
}

const maxWalkEntries = 10000

type grepMatch struct {
	Path string `json:"path"`
	Line int    `json:"line"`
	Text string `json:"text"`
}

func (r *Registry) runGrep(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Pattern string `json:"pattern"`
		Path    string `json:"path"`
		Glob    string `json:"glob"`
		Limit   int    `json:"limit"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if len(args.Pattern) > r.limits.MaxPatternBytes || args.Pattern == "" {
		return failure(errors.New("pattern is required and must be within the size limit"))
	}
	re, err := regexp.Compile(args.Pattern)
	if err != nil {
		return failure(fmt.Errorf("invalid regular expression: %w", err))
	}
	base, err := cleanRelative(args.Path, true)
	if err != nil {
		return failure(err)
	}
	globPattern := ""
	if strings.TrimSpace(args.Glob) != "" {
		if len(args.Glob) > r.limits.MaxPatternBytes {
			return failure(errors.New("glob exceeds the limit"))
		}
		globPattern, err = validateGlobPattern(args.Glob)
		if err != nil {
			return failure(err)
		}
	}
	limit := args.Limit
	if limit <= 0 || limit > r.limits.MaxGrepMatches {
		limit = r.limits.MaxGrepMatches
	}
	info, err := r.root.Stat(base)
	if err != nil {
		return failure(err)
	}
	if !info.IsDir() {
		if !info.Mode().IsRegular() {
			return failure(errors.New("search path is not a regular file or directory"))
		}
		rel := filepath.ToSlash(base)
		if globPattern != "" && !matchGlob(globPattern, path.Base(rel)) && !matchGlob(globPattern, rel) {
			return success(map[string]any{"matches": []grepMatch{}, "truncated": false, "files": 0}, Outcome{})
		}
		matches, truncated, err := r.grepFile(ctx, rel, re, limit)
		if err != nil {
			return failure(err)
		}
		return success(map[string]any{"matches": matches, "truncated": truncated, "files": 1}, Outcome{})
	}

	matches := make([]grepMatch, 0)
	truncated := false
	files := 0
	err = fs.WalkDir(r.root.FS(), base, func(p string, d fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if err := r.hasContext(ctx); err != nil {
			return err
		}
		if p == "." {
			return nil
		}
		if p == ".git" || strings.HasPrefix(p, ".git/") {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.Type()&os.ModeSymlink != 0 || d.IsDir() {
			return nil
		}
		if !d.Type().IsRegular() {
			return nil
		}
		if globPattern != "" && !matchGlob(globPattern, p) && !matchGlob(globPattern, path.Base(p)) {
			return nil
		}
		files++
		if files > maxGrepFiles {
			truncated = true
			return fs.SkipAll
		}
		found, fileTruncated, err := r.grepFile(ctx, p, re, limit-len(matches))
		if err != nil {
			// Unreadable, oversized, or binary files are skipped rather than
			// aborting a repository-wide search.
			return nil
		}
		matches = append(matches, found...)
		if fileTruncated || len(matches) >= limit {
			truncated = true
			return fs.SkipAll
		}
		return nil
	})
	if err != nil && !errors.Is(err, context.Canceled) {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	return success(map[string]any{"matches": matches, "truncated": truncated, "files": files}, Outcome{})
}

const maxGrepFiles = 5000

func (r *Registry) grepFile(ctx context.Context, rel string, re *regexp.Regexp, limit int) ([]grepMatch, bool, error) {
	if limit <= 0 {
		return nil, true, nil
	}
	data, err := r.readFileLimited(rel, r.limits.MaxReadFileBytes)
	if err != nil {
		return nil, false, err
	}
	if validateText(data) != nil {
		return nil, false, errors.New("not UTF-8 text")
	}
	scanner := bufio.NewScanner(strings.NewReader(string(data)))
	scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	out := make([]grepMatch, 0)
	lineNo := 0
	truncated := false
	for scanner.Scan() {
		lineNo++
		if err := r.hasContext(ctx); err != nil {
			return nil, false, err
		}
		line := scanner.Text()
		if re.MatchString(line) {
			if len(out) >= limit {
				truncated = true
				break
			}
			text, cut := truncateUTF8Bytes(line, r.limits.MaxLineBytes)
			if cut {
				truncated = true
			}
			out = append(out, grepMatch{Path: rel, Line: lineNo, Text: text})
		}
	}
	if err := scanner.Err(); err != nil {
		// A line longer than the scanner cap is skipped; other lines still
		// provide bounded results only if scanning reached EOF.
		return out, true, nil
	}
	return out, truncated, nil
}
