package tools

import (
	"io"
	"os"
	"path"
	"path/filepath"
	"strings"
)

const (
	maxGitignoreBytes = 64 << 10
	maxGitignoreRules = 2000
)

type gitignoreRule struct {
	base     string
	pattern  string
	negated  bool
	dirOnly  bool
	anchored bool
}

// gitignoreMatcher implements a bounded subset of gitignore: root and nested
// .gitignore files, ! negation, trailing-slash directory patterns, anchored
// patterns with '/', '**' segments, and last-match-wins ordering. .git itself
// is always skipped by glob/grep independently of this matcher.
type gitignoreMatcher struct {
	rules []gitignoreRule
}

func newGitignoreMatcher() *gitignoreMatcher { return &gitignoreMatcher{} }

func (m *gitignoreMatcher) AddDir(root *os.Root, dir string) {
	if m == nil || root == nil || len(m.rules) >= maxGitignoreRules {
		return
	}
	dir = strings.TrimPrefix(filepath.ToSlash(dir), "./")
	if dir == "." {
		dir = ""
	}
	name := ".gitignore"
	if dir != "" {
		name = path.Join(dir, ".gitignore")
	}
	f, err := root.Open(name)
	if err != nil {
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > maxGitignoreBytes {
		return
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxGitignoreBytes))
	if err != nil {
		return
	}
	m.addContent(dir, string(raw))
}

// AddAncestors loads .gitignore files from the project root down to base
// (inclusive) so a search rooted in a subdirectory still honors parent rules.
func (m *gitignoreMatcher) AddAncestors(root *os.Root, base string) {
	if m == nil || root == nil {
		return
	}
	base = strings.TrimPrefix(filepath.ToSlash(base), "./")
	if base == "." {
		base = ""
	}
	m.AddDir(root, ".")
	if base == "" {
		return
	}
	parts := strings.Split(base, "/")
	for i := range parts {
		m.AddDir(root, strings.Join(parts[:i+1], "/"))
	}
}

func (m *gitignoreMatcher) addContent(base, content string) {
	for _, line := range strings.Split(content, "\n") {
		line = strings.TrimSuffix(line, "\r")
		if strings.TrimSpace(line) == "" || strings.HasPrefix(strings.TrimLeft(line, " "), "#") {
			continue
		}
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		rule := gitignoreRule{base: base}
		if strings.HasPrefix(line, "!") {
			rule.negated = true
			line = line[1:]
		}
		if strings.HasPrefix(line, "\\") {
			line = line[1:]
		}
		if strings.HasSuffix(line, "/") {
			rule.dirOnly = true
			line = strings.TrimRight(line, "/")
		}
		if strings.HasPrefix(line, "/") {
			rule.anchored = true
			line = strings.TrimLeft(line, "/")
		} else if strings.Contains(line, "/") {
			rule.anchored = true
		}
		if line == "" {
			continue
		}
		rule.pattern = line
		m.rules = append(m.rules, rule)
		if len(m.rules) >= maxGitignoreRules {
			return
		}
	}
}

func (r gitignoreRule) matches(sub string, isDir bool) bool {
	parts := strings.Split(sub, "/")
	for i := range parts {
		isDirPrefix := i < len(parts)-1 || isDir
		if r.dirOnly && !isDirPrefix {
			continue
		}
		if r.anchored {
			candidate := strings.Join(parts[:i+1], "/")
			if matchGlob(r.pattern, candidate) {
				return true
			}
			continue
		}
		if ok, _ := path.Match(r.pattern, parts[i]); ok {
			return true
		}
	}
	return false
}

// Ignored reports whether rel is ignored by the accumulated rules.
func (m *gitignoreMatcher) Ignored(rel string, isDir bool) bool {
	if m == nil || len(m.rules) == 0 {
		return false
	}
	rel = strings.TrimPrefix(filepath.ToSlash(rel), "./")
	ignored := false
	for _, rule := range m.rules {
		sub := rel
		if rule.base != "" {
			if rel == rule.base {
				// A nested .gitignore does not apply to its own directory entry.
				continue
			}
			if !strings.HasPrefix(rel, rule.base+"/") {
				continue
			}
			sub = strings.TrimPrefix(rel, rule.base+"/")
		}
		if rule.matches(sub, isDir) {
			ignored = !rule.negated
		}
	}
	return ignored
}
