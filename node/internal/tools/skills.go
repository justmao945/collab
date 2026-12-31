package tools

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
)

const (
	maxSkillListEntries = 200
	maxSkillListDepth   = 3
	maxSkillFileBytes   = 64000
	skillURLPrefix      = "skill://"
)

// Skill is one frozen skill catalog entry exposed to read/list skill:// paths.
type Skill struct {
	Name   string
	Source string
	Dir    string
	SHA256 string
}

// SetSkills installs the Worker's frozen skill catalog. It is called once
// before tool execution begins.
func (r *Registry) SetSkills(list []Skill) {
	if len(list) == 0 {
		r.skills = nil
		return
	}
	out := make(map[string]Skill, len(list))
	for _, s := range list {
		out[s.Name] = s
	}
	r.skills = out
}

func isSkillPath(raw string) bool {
	return strings.HasPrefix(strings.TrimSpace(raw), skillURLPrefix)
}

func splitSkillURL(raw string) (name, rel string, err error) {
	raw = strings.TrimSpace(raw)
	if !strings.HasPrefix(raw, skillURLPrefix) {
		return "", "", errors.New("invalid skill path")
	}
	rest := strings.TrimPrefix(raw, skillURLPrefix)
	if rest == "" || strings.ContainsRune(rest, 0) {
		return "", "", errors.New("invalid skill path")
	}
	parts := strings.SplitN(rest, "/", 2)
	name = parts[0]
	if name == "" {
		return "", "", errors.New("invalid skill path")
	}
	if len(parts) == 2 {
		rel = parts[1]
		if strings.ContainsRune(rel, 0) || strings.HasPrefix(rel, "/") {
			return "", "", errors.New("invalid skill resource path")
		}
		if rel != "" {
			clean := path.Clean(rel)
			if clean == "." {
				rel = ""
			} else if clean == ".." || strings.HasPrefix(clean, "../") || strings.HasPrefix(clean, "/") {
				return "", "", errors.New("skill resource path escapes the skill directory")
			} else {
				rel = clean
			}
		}
	}
	return name, rel, nil
}

func (r *Registry) lookupSkill(name string) (Skill, bool) {
	if r.skills == nil {
		return Skill{}, false
	}
	s, ok := r.skills[name]
	return s, ok
}

func (r *Registry) runReadSkill(ctx context.Context, rawPath string, offset, limit int) Outcome {
	if argsOffset, ok := skillReadArgs(offset, limit); !ok {
		return failure(errors.New("offset and limit must be positive"))
	} else {
		offset, limit = argsOffset.offset, argsOffset.limit
	}
	name, rel, err := splitSkillURL(rawPath)
	if err != nil {
		return failure(err)
	}
	skill, ok := r.lookupSkill(name)
	if !ok {
		return failure(fmt.Errorf("unknown skill %q", name))
	}
	echoPath := skillURLPrefix + name
	if rel != "" {
		echoPath += "/" + rel
	}
	var data []byte
	if rel == "" {
		data, err = r.readSkillFile(ctx, skill, true)
	} else {
		data, err = r.readSkillResource(ctx, skill, rel)
	}
	if err != nil {
		return failure(err)
	}
	if err := validateText(data); err != nil {
		return failure(err)
	}
	return skillReadSuccess(ctx, r, echoPath, data, offset, limit)
}

type skillOffsets struct{ offset, limit int }

func skillReadArgs(offset, limit int) (skillOffsets, bool) {
	if offset < 0 || limit < 0 {
		return skillOffsets{}, false
	}
	if offset == 0 {
		offset = 1
	}
	return skillOffsets{offset: offset, limit: limit}, true
}

func (r *Registry) readSkillFile(ctx context.Context, skill Skill, verifyHash bool) ([]byte, error) {
	if err := ctxErr(ctx); err != nil {
		return nil, err
	}
	var f *os.File
	var err error
	if strings.HasPrefix(skill.Source, "user:") {
		f, err = os.Open(filepath.Join(skill.Dir, "SKILL.md"))
	} else {
		root, rerr := os.OpenRoot(skill.Dir)
		if rerr != nil {
			return nil, errors.New("skill is no longer available")
		}
		defer root.Close()
		f, err = root.Open("SKILL.md")
	}
	if err != nil {
		return nil, errors.New("skill file is unavailable")
	}
	defer f.Close()
	data, err := readRegularFileLimited(f, maxSkillFileBytes)
	if err != nil {
		return nil, err
	}
	if verifyHash {
		sum := sha256.Sum256(data)
		if hex.EncodeToString(sum[:]) != skill.SHA256 {
			return nil, errors.New("skill file changed since the worker started")
		}
	}
	return data, nil
}

func (r *Registry) readSkillResource(ctx context.Context, skill Skill, rel string) ([]byte, error) {
	if err := ctxErr(ctx); err != nil {
		return nil, err
	}
	maxBytes := r.limits.MaxReadFileBytes
	if maxBytes <= 0 {
		maxBytes = 4 << 20
	}
	var f *os.File
	var err error
	if strings.HasPrefix(skill.Source, "user:") {
		f, err = os.Open(filepath.Join(skill.Dir, filepath.FromSlash(rel)))
	} else {
		root, rerr := os.OpenRoot(skill.Dir)
		if rerr != nil {
			return nil, errors.New("skill is no longer available")
		}
		defer root.Close()
		f, err = root.Open(filepath.FromSlash(rel))
	}
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, errors.New("skill resource not found")
		}
		return nil, errors.New("skill resource is unavailable")
	}
	defer f.Close()
	return readRegularFileLimited(f, maxBytes)
}

func ctxErr(ctx context.Context) error {
	if ctx == nil {
		return nil
	}
	return ctx.Err()
}

func readRegularFileLimited(f *os.File, maxBytes int64) ([]byte, error) {
	info, err := f.Stat()
	if err != nil {
		return nil, errors.New("file cannot be read")
	}
	if !info.Mode().IsRegular() {
		return nil, errors.New("only regular files can be read")
	}
	if info.Size() > maxBytes {
		return nil, fmt.Errorf("file exceeds the %d byte limit", maxBytes)
	}
	data, err := io.ReadAll(io.LimitReader(f, maxBytes+1))
	if err != nil {
		return nil, errors.New("file cannot be read")
	}
	if int64(len(data)) > maxBytes {
		return nil, fmt.Errorf("file exceeds the %d byte limit", maxBytes)
	}
	return data, nil
}

func skillReadSuccess(ctx context.Context, r *Registry, path string, data []byte, offset, limit int) Outcome {
	if limit == 0 || limit > r.limits.MaxReadLines {
		limit = r.limits.MaxReadLines
	}
	maxBytes := r.limits.MaxReadBytes
	if maxBytes <= 0 {
		maxBytes = 256 << 10
	}
	text := string(data)
	lines := strings.Split(text, "\n")
	total := len(lines)
	if len(data) > 0 && strings.HasSuffix(text, "\n") {
		total--
	}
	if offset > total {
		return success(map[string]any{
			"path": path, "content": "", "offset": offset, "totalLines": total, "truncated": false,
		}, Outcome{})
	}
	var b strings.Builder
	truncated := false
	taken := 0
	for idx := offset - 1; idx < len(lines) && taken < limit; idx++ {
		if err := ctxErr(ctx); err != nil {
			return failure(err)
		}
		line := lines[idx]
		if idx < len(lines)-1 {
			line += "\n"
		}
		if int64(b.Len()+len(line)) > maxBytes {
			remain := int(maxBytes) - b.Len()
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
		"path": path, "content": b.String(), "offset": offset, "totalLines": total, "truncated": truncated,
	}, Outcome{})
}

func (r *Registry) runListSkill(ctx context.Context, rawPath string) Outcome {
	name, rel, err := splitSkillURL(rawPath)
	if err != nil {
		return failure(err)
	}
	skill, ok := r.lookupSkill(name)
	if !ok {
		return failure(fmt.Errorf("unknown skill %q", name))
	}
	root, err := os.OpenRoot(skill.Dir)
	if err != nil {
		return failure(errors.New("skill is no longer available"))
	}
	defer root.Close()
	base := "."
	if rel != "" {
		base = filepath.FromSlash(rel)
		info, serr := root.Stat(base)
		if serr != nil {
			if errors.Is(serr, fs.ErrNotExist) {
				return failure(errors.New("skill resource not found"))
			}
			return failure(errors.New("skill resource is unavailable"))
		}
		if !info.IsDir() {
			return failure(errors.New("path is not a directory"))
		}
	}
	entries := make([]map[string]any, 0)
	truncated := false
	stop := false
	var walk func(relDir string, depth int) error
	walk = func(relDir string, depth int) error {
		if stop {
			return nil
		}
		if err := ctxErr(ctx); err != nil {
			return err
		}
		f, err := root.Open(relDir)
		if err != nil {
			return err
		}
		defer f.Close()
		remaining := maxSkillListEntries - len(entries)
		if remaining <= 0 {
			truncated = true
			stop = true
			return nil
		}
		items, more, err := r.readDirectoryLimited(ctx, f, remaining)
		if err != nil {
			return err
		}
		if more {
			truncated = true
		}
		for _, e := range items {
			if stop {
				return nil
			}
			nameRel := e.Name()
			if relDir != "." {
				nameRel = path.Join(filepath.ToSlash(relDir), e.Name())
			}
			kind := "other"
			switch {
			case e.IsDir():
				kind = "dir"
			case e.Type()&os.ModeSymlink != 0:
				kind = "symlink"
			case e.Type().IsRegular():
				kind = "file"
			}
			entries = append(entries, map[string]any{"name": nameRel, "kind": kind})
			if len(entries) >= maxSkillListEntries {
				truncated = true
				stop = true
				return nil
			}
			if kind == "dir" && depth < maxSkillListDepth {
				child := e.Name()
				if relDir != "." {
					child = path.Join(filepath.ToSlash(relDir), e.Name())
				}
				if err := walk(filepath.FromSlash(child), depth+1); err != nil {
					return err
				}
			}
		}
		if more {
			stop = true
		}
		return nil
	}
	if err := walk(base, 1); err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return failure(errors.New("skill resource not found"))
		}
		return failure(errors.New("skill cannot be listed"))
	}
	echoPath := skillURLPrefix + name
	if rel != "" {
		echoPath += "/" + rel
	}
	return success(map[string]any{
		"path": echoPath, "entries": entries, "truncated": truncated,
	}, Outcome{})
}
