package tools

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
)

type grepMatch struct {
	Path string `json:"path"`
	Line int    `json:"line"`
	Text string `json:"text"`
}

func (r *Registry) runGrep(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Pattern          string `json:"pattern"`
		Path             string `json:"path"`
		Glob             string `json:"glob"`
		Limit            int    `json:"limit"`
		RespectGitignore *bool  `json:"respectGitignore"`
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
	respect := args.RespectGitignore == nil || *args.RespectGitignore
	var ignore *gitignoreMatcher
	if respect {
		ignore = newGitignoreMatcher()
		ignore.AddAncestors(r.root, filepath.ToSlash(base))
	}
	if !info.IsDir() {
		if !info.Mode().IsRegular() {
			return failure(errors.New("search path is not a regular file or directory"))
		}
		rel := filepath.ToSlash(base)
		if respect && ignore.Ignored(rel, false) {
			return success(map[string]any{"matches": []grepMatch{}, "truncated": false, "files": 0}, Outcome{})
		}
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
			if d.IsDir() && respect && p != filepath.ToSlash(base) {
				if ignore.Ignored(p, true) {
					return fs.SkipDir
				}
				ignore.AddDir(r.root, p)
			}
			return nil
		}
		if !d.Type().IsRegular() {
			return nil
		}
		if respect && ignore.Ignored(p, false) {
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
	data, err := r.readFileLimited(ctx, rel, r.limits.MaxReadFileBytes)
	if err != nil {
		return nil, false, err
	}
	if validateText(data) != nil {
		return nil, false, errors.New("not UTF-8 text")
	}
	scanner := bufio.NewScanner(bytes.NewReader(data))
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
