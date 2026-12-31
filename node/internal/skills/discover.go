package skills

import (
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"collab/node/internal/model"
)

type sourceSpec struct {
	label       string
	path        string
	contained   bool
	containRoot string
}

type candidate struct {
	name      string
	source    sourceSpec
	dir       string
	skillFile string
}

// Discover scans the four fixed skill sources and returns immutable snapshots
// of winning enabled skills sorted by name. Disabled skills are parsed but not
// included; a malformed winning candidate or escaped contained symlink fails.
func Discover(projectRoot, dataDir string) ([]model.SkillSnapshot, error) {
	sources := []sourceSpec{
		{label: SourceProjectAgents, path: filepath.Join(projectRoot, ".agents", "skills"), contained: true, containRoot: projectRoot},
		{label: SourceProjectClaude, path: filepath.Join(projectRoot, ".claude", "skills"), contained: true, containRoot: projectRoot},
		{label: SourceDataDir, path: filepath.Join(dataDir, "skills"), contained: true, containRoot: dataDir},
	}
	if home, err := os.UserHomeDir(); err == nil && strings.TrimSpace(home) != "" {
		sources = append(sources, sourceSpec{label: SourceUser, path: filepath.Join(home, ".agents", "skills")})
	}
	seen := map[string]bool{}
	candidates := make([]candidate, 0)
	for _, src := range sources {
		found, err := scanSource(src, seen)
		if err != nil {
			return nil, err
		}
		candidates = append(candidates, found...)
		if len(candidates) > MaxSkillCandidates {
			return nil, fmt.Errorf("skill candidates exceed the %d candidate limit", MaxSkillCandidates)
		}
	}
	out := make([]model.SkillSnapshot, 0, len(candidates))
	for _, c := range candidates {
		data, err := readSkillFile(c.skillFile)
		if err != nil {
			return nil, fmt.Errorf("skill %q: %v", c.name, err)
		}
		parsed, err := Parse(data, c.name)
		if err != nil {
			return nil, fmt.Errorf("skill %q: %v", c.name, err)
		}
		parsed.Dir = c.dir
		parsed.Source = c.source.label
		if !parsed.Enabled {
			continue
		}
		out = append(out, parsed.Snapshot())
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

func scanSource(src sourceSpec, seen map[string]bool) ([]candidate, error) {
	info, err := os.Lstat(src.path)
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, nil
		}
		return nil, fmt.Errorf("skill source %s: unavailable", src.label)
	}
	_ = info
	resolvedSource, err := filepath.EvalSymlinks(src.path)
	if err != nil {
		return nil, fmt.Errorf("skill source %s: invalid symbolic link", src.label)
	}
	resolvedSource = filepath.Clean(resolvedSource)
	if src.contained && !pathContains(src.containRoot, resolvedSource) {
		return nil, fmt.Errorf("skill source %s: escapes root", src.label)
	}
	rootInfo, err := os.Stat(resolvedSource)
	if err != nil {
		return nil, fmt.Errorf("skill source %s: unavailable", src.label)
	}
	if !rootInfo.IsDir() {
		return nil, fmt.Errorf("skill source %s: not a directory", src.label)
	}
	entries, err := os.ReadDir(resolvedSource)
	if err != nil {
		return nil, fmt.Errorf("skill source %s: cannot be read", src.label)
	}
	found := make([]candidate, 0)
	for _, entry := range entries {
		name := entry.Name()
		if seen[name] {
			continue
		}
		isSymlink := entry.Type()&fs.ModeSymlink != 0
		if !entry.IsDir() && !isSymlink {
			continue
		}
		entryPath := filepath.Join(resolvedSource, name)
		resolvedDir, err := filepath.EvalSymlinks(entryPath)
		if err != nil {
			if isSymlink {
				return nil, fmt.Errorf("skill source %s: invalid symbolic link", src.label)
			}
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			return nil, fmt.Errorf("skill source %s: cannot inspect candidate", src.label)
		}
		resolvedDir = filepath.Clean(resolvedDir)
		dirInfo, err := os.Stat(resolvedDir)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			return nil, fmt.Errorf("skill source %s: cannot inspect candidate", src.label)
		}
		if !dirInfo.IsDir() {
			continue
		}
		if src.contained && !pathContains(resolvedSource, resolvedDir) {
			return nil, fmt.Errorf("skill %q: directory escapes source root", name)
		}
		skillPath := filepath.Join(resolvedDir, "SKILL.md")
		resolvedSkill, err := filepath.EvalSymlinks(skillPath)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			return nil, fmt.Errorf("skill %q: invalid symbolic link", name)
		}
		resolvedSkill = filepath.Clean(resolvedSkill)
		skillInfo, err := os.Stat(resolvedSkill)
		if err != nil {
			return nil, fmt.Errorf("skill %q: cannot inspect SKILL.md", name)
		}
		if !skillInfo.Mode().IsRegular() {
			return nil, fmt.Errorf("skill %q: SKILL.md is not a regular file", name)
		}
		if src.contained && !pathContains(resolvedDir, resolvedSkill) {
			return nil, fmt.Errorf("skill %q: SKILL.md escapes skill directory", name)
		}
		if !ValidName(name) {
			return nil, fmt.Errorf("skill source %s: invalid skill directory name %q", src.label, name)
		}
		found = append(found, candidate{name: name, source: src, dir: resolvedDir, skillFile: resolvedSkill})
		seen[name] = true
	}
	return found, nil
}

func readSkillFile(path string) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, errors.New("SKILL.md cannot be read")
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, errors.New("SKILL.md cannot be read")
	}
	if !info.Mode().IsRegular() {
		return nil, errors.New("SKILL.md is not a regular file")
	}
	if info.Size() > MaxSkillFileBytes {
		return nil, fmt.Errorf("SKILL.md exceeds the %d byte limit", MaxSkillFileBytes)
	}
	data, err := io.ReadAll(io.LimitReader(f, MaxSkillFileBytes+1))
	if err != nil {
		return nil, errors.New("SKILL.md cannot be read")
	}
	if len(data) > MaxSkillFileBytes {
		return nil, fmt.Errorf("SKILL.md exceeds the %d byte limit", MaxSkillFileBytes)
	}
	return data, nil
}

func pathContains(parent, child string) bool {
	parent = filepath.Clean(parent)
	child = filepath.Clean(child)
	rel, err := filepath.Rel(parent, child)
	if err != nil || filepath.IsAbs(rel) {
		return false
	}
	return rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)))
}
