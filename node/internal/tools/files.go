package tools

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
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
	if isSkillPath(args.Path) {
		return r.runReadSkill(ctx, args.Path, args.Offset, args.Limit)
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
	if isImagePath(name) {
		info, err := r.root.Stat(name)
		if err != nil {
			return failure(err)
		}
		if !info.Mode().IsRegular() {
			return failure(errors.New("only regular files can be read"))
		}
		return r.readImageOutcome(ctx, name, info.Size())
	}
	data, err := r.readFileLimited(ctx, name, r.limits.MaxReadFileBytes)
	if err != nil {
		return failure(err)
	}
	if err := validateText(data); err != nil {
		return failure(err)
	}
	text := string(data)
	lines := strings.Split(text, "\n")
	total := len(lines)
	if len(data) > 0 && strings.HasSuffix(text, "\n") {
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
		if idx < len(lines)-1 {
			line += "\n"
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
	if isSkillPath(args.Path) {
		return r.runListSkill(ctx, args.Path)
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
	entries, truncated, err := r.readDirectoryLimited(ctx, f, r.limits.MaxDirectoryEntries)
	if err != nil {
		return failure(err)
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
		Path       string     `json:"path"`
		OldString  string     `json:"old_string"`
		NewString  string     `json:"new_string"`
		ReplaceAll bool       `json:"replace_all"`
		Edits      []editSpec `json:"edits"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if args.Edits != nil {
		if args.OldString != "" || args.NewString != "" || args.ReplaceAll {
			return failure(errors.New("provide either old_string/new_string or edits, not both"))
		}
	} else {
		if args.OldString == "" {
			return failure(errors.New("old_string must not be empty"))
		}
		if len(args.OldString) > r.limits.MaxWriteBytes || len(args.NewString) > r.limits.MaxWriteBytes {
			return failure(errors.New("edit arguments exceed the content limit"))
		}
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
	data, err := r.readFileLimited(ctx, name, int64(r.limits.MaxWriteBytes))
	if err != nil {
		return failure(err)
	}
	if err := validateText(data); err != nil {
		return failure(err)
	}
	content := string(data)
	var next string
	count := 0
	if args.Edits != nil {
		next, err = applyMultiEdit(content, args.Edits, r.limits.MaxWriteBytes)
		if err != nil {
			return failure(err)
		}
		count = len(args.Edits)
	} else {
		count = strings.Count(content, args.OldString)
		if count == 0 {
			return failure(errors.New("old_string was not found"))
		}
		if count > 1 && !args.ReplaceAll {
			return failure(fmt.Errorf("old_string matches %d locations; add surrounding context or set replace_all", count))
		}
		next = strings.Replace(content, args.OldString, args.NewString, 1)
		if args.ReplaceAll {
			next = strings.ReplaceAll(content, args.OldString, args.NewString)
		}
		if len(next) > r.limits.MaxWriteBytes {
			return failure(errors.New("resulting file exceeds the write limit"))
		}
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	info, err := r.root.Lstat(name)
	if err != nil {
		return failure(err)
	}
	renamed, err := r.atomicWrite(name, []byte(next), info.Mode().Perm())
	if err != nil {
		return mutationFailure(err, renamed)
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
		old, err = r.readFileLimited(ctx, name, int64(r.limits.MaxWriteBytes))
		if err != nil {
			return failure(err)
		}
	} else if !isNotExist(err) {
		return failure(err)
	}
	renamed, err := r.atomicWrite(name, []byte(args.Content), perm)
	if err != nil {
		return mutationFailure(err, renamed)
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
		Pattern          string `json:"pattern"`
		Limit            int    `json:"limit"`
		RespectGitignore *bool  `json:"respectGitignore"`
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
	respect := args.RespectGitignore == nil || *args.RespectGitignore
	var ignore *gitignoreMatcher
	if respect {
		ignore = newGitignoreMatcher()
		ignore.AddDir(r.root, ".")
	}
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
		if respect && ignore.Ignored(p, d.IsDir()) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.IsDir() {
			ignore.AddDir(r.root, p)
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
