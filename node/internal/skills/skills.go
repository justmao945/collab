// Package skills discovers and validates Agent Node skills. Skills are
// non-recursive <source>/<name>/SKILL.md directories with strict YAML
// front-matter. Discovery yields immutable snapshots; SKILL.md content is read
// live through tools with its frozen SHA-256 re-verified.
package skills

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"
	"unicode/utf8"

	"gopkg.in/yaml.v3"

	"collab/node/internal/model"
)

const (
	MaxSkillFileBytes   = 64000
	MaxFrontMatterBytes = 8 << 10
	MaxSkillCandidates  = 32
	MaxCatalogBytes     = 16 << 10
	maxDescriptionBytes = 1024
	SourceProjectAgents = "project:.agents/skills"
	SourceProjectClaude = "project:.claude/skills"
	SourceDataDir       = "dataDir:skills"
	SourceUser          = "user:~/.agents/skills"
)

var skillNamePattern = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,63}$`)

// Skill is one parsed winning skill candidate.
type Skill struct {
	Name        string
	Description string
	Enabled     bool
	Source      string
	Dir         string
	SHA256      string
	Metadata    map[string]any
}

// Snapshot returns the internal frozen catalog entry.
func (s Skill) Snapshot() model.SkillSnapshot {
	return model.SkillSnapshot{
		Name:        s.Name,
		Description: s.Description,
		Source:      s.Source,
		Dir:         s.Dir,
		SHA256:      s.SHA256,
	}
}

// ValidName reports whether name matches the skill name grammar.
func ValidName(name string) bool { return skillNamePattern.MatchString(name) }

// Parse validates one SKILL.md file. data is the complete file bytes and
// dirName is the directory name the skill was discovered under.
func Parse(data []byte, dirName string) (Skill, error) {
	if len(data) > MaxSkillFileBytes {
		return Skill{}, fmt.Errorf("exceeds the %d byte limit", MaxSkillFileBytes)
	}
	if bytes.IndexByte(data, 0) >= 0 {
		return Skill{}, errors.New("contains NUL byte")
	}
	if !utf8.Valid(data) {
		return Skill{}, errors.New("is not valid UTF-8 text")
	}
	fm, err := extractFrontMatter(data)
	if err != nil {
		return Skill{}, err
	}
	if len(fm) > MaxFrontMatterBytes {
		return Skill{}, fmt.Errorf("front matter exceeds %d bytes", MaxFrontMatterBytes)
	}
	root, err := parseYAML(fm)
	if err != nil {
		return Skill{}, err
	}
	skillName := dirName
	description := ""
	descriptionSet := false
	enabled := true
	metadata := map[string]any{}
	for i := 0; i+1 < len(root.Content); i += 2 {
		keyNode := root.Content[i]
		valNode := root.Content[i+1]
		key := keyNode.Value
		switch key {
		case "name":
			if valNode.Tag != "!!str" {
				return Skill{}, errors.New("name must be a string")
			}
			skillName = valNode.Value
		case "description":
			if valNode.Tag != "!!str" {
				return Skill{}, errors.New("description must be a string")
			}
			descriptionSet = true
			description = strings.Join(strings.Fields(valNode.Value), " ")
		case "enabled":
			if valNode.Tag != "!!bool" {
				return Skill{}, errors.New("enabled must be a boolean")
			}
			var b bool
			if err := valNode.Decode(&b); err != nil {
				return Skill{}, errors.New("enabled must be a boolean")
			}
			enabled = b
		default:
			var v any
			if err := valNode.Decode(&v); err != nil {
				return Skill{}, fmt.Errorf("field %q is invalid", key)
			}
			metadata[key] = v
		}
	}
	if !skillNamePattern.MatchString(dirName) {
		return Skill{}, fmt.Errorf("directory name %q is not a valid skill name", dirName)
	}
	if !skillNamePattern.MatchString(skillName) {
		return Skill{}, errors.New("name is not a valid skill name")
	}
	if skillName != dirName {
		return Skill{}, errors.New("name does not match its directory name")
	}
	if !descriptionSet || description == "" {
		return Skill{}, errors.New("description is required")
	}
	if len(description) > maxDescriptionBytes {
		return Skill{}, fmt.Errorf("description exceeds %d bytes", maxDescriptionBytes)
	}
	sum := sha256.Sum256(data)
	return Skill{
		Name: skillName, Description: description, Enabled: enabled,
		SHA256: hex.EncodeToString(sum[:]), Metadata: metadata,
	}, nil
}

func extractFrontMatter(data []byte) ([]byte, error) {
	pos := 0
	firstEnd := bytes.IndexByte(data, '\n')
	if firstEnd < 0 {
		return nil, errors.New("missing YAML front matter")
	}
	first := string(data[:firstEnd])
	if strings.TrimRight(first, "\r") != "---" {
		return nil, errors.New("missing YAML front matter")
	}
	start := firstEnd + 1
	pos = start
	for pos <= len(data) {
		end := bytes.IndexByte(data[pos:], '\n')
		var line string
		next := len(data)
		if end >= 0 {
			line = string(data[pos : pos+end])
			next = pos + end + 1
		} else {
			line = string(data[pos:])
		}
		if strings.TrimRight(line, "\r") == "---" {
			return data[start:pos], nil
		}
		if end < 0 {
			break
		}
		pos = next
	}
	return nil, errors.New("unterminated YAML front matter")
}

func parseYAML(fm []byte) (*yaml.Node, error) {
	if len(bytes.TrimSpace(fm)) == 0 {
		return nil, errors.New("empty YAML front matter")
	}
	dec := yaml.NewDecoder(bytes.NewReader(fm))
	var doc yaml.Node
	if err := dec.Decode(&doc); err != nil {
		if errors.Is(err, io.EOF) {
			return nil, errors.New("empty YAML front matter")
		}
		return nil, errors.New("malformed YAML front matter")
	}
	var extra yaml.Node
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		return nil, errors.New("YAML front matter must contain one document")
	}
	if doc.Kind != yaml.DocumentNode || len(doc.Content) != 1 {
		return nil, errors.New("malformed YAML front matter")
	}
	root := doc.Content[0]
	if root.Kind != yaml.MappingNode {
		return nil, errors.New("YAML front matter must be a mapping")
	}
	if err := validateYAMLNode(root); err != nil {
		return nil, err
	}
	return root, nil
}

var allowedYAMLTags = map[string]bool{
	"!!map": true, "!!seq": true, "!!str": true, "!!bool": true,
	"!!int": true, "!!float": true, "!!null": true, "!!timestamp": true,
}

func validateYAMLNode(n *yaml.Node) error {
	if n == nil {
		return nil
	}
	if n.Kind == yaml.AliasNode {
		return errors.New("YAML aliases are not allowed")
	}
	if n.Anchor != "" {
		return errors.New("YAML anchors are not allowed")
	}
	if n.Tag != "" && !allowedYAMLTags[n.Tag] {
		return errors.New("YAML tags are not allowed")
	}
	if n.Kind == yaml.MappingNode {
		seen := map[string]bool{}
		for i := 0; i+1 < len(n.Content); i += 2 {
			k := n.Content[i]
			if k.Kind != yaml.ScalarNode || k.Tag != "!!str" {
				return errors.New("YAML mapping keys must be strings")
			}
			if seen[k.Value] {
				return fmt.Errorf("duplicate YAML key %q", k.Value)
			}
			seen[k.Value] = true
			if err := validateYAMLNode(n.Content[i+1]); err != nil {
				return err
			}
		}
		return nil
	}
	for _, child := range n.Content {
		if err := validateYAMLNode(child); err != nil {
			return err
		}
	}
	return nil
}

// FormatCatalog renders the system-prompt skill catalog or "" when there are
// no enabled skills. The whole section must fit within MaxCatalogBytes.
func FormatCatalog(snapshots []model.SkillSnapshot) (string, error) {
	if len(snapshots) == 0 {
		return "", nil
	}
	var b strings.Builder
	b.WriteString("## Available skills\n\n")
	b.WriteString("Load a skill with read(\"skill://<name>\") before applying it. Bundled resources are available via read(\"skill://<name>/<rel>\") and list(\"skill://<name>\").\n")
	for _, s := range snapshots {
		b.WriteString("\n- ")
		b.WriteString(s.Name)
		b.WriteString(": ")
		b.WriteString(s.Description)
	}
	section := b.String()
	if len(section) > MaxCatalogBytes {
		return "", fmt.Errorf("skill catalog exceeds %d bytes", MaxCatalogBytes)
	}
	return section, nil
}
