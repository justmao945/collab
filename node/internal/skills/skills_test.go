package skills

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"collab/node/internal/model"
)

const testSkill = `---
name: demo
description: >
  First line
  second line.
globs: ["*.go"]
---
# Demo

Body here.
`

func TestParseStrictFrontMatter(t *testing.T) {
	sk, err := Parse([]byte(testSkill), "demo")
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	if sk.Name != "demo" || sk.Description != "First line second line." || !sk.Enabled {
		t.Fatalf("unexpected skill: %+v", sk)
	}
	if _, ok := sk.Metadata["globs"]; !ok {
		t.Fatalf("unknown field not kept as metadata: %+v", sk.Metadata)
	}
	if sk.SHA256 == "" || len(sk.SHA256) != 64 {
		t.Fatalf("missing sha256: %q", sk.SHA256)
	}
	cases := []struct {
		name string
		data string
		want string
	}{
		{"missing description", "---\nname: demo\n---\n", "description is required"},
		{"name mismatch", "---\nname: other\ndescription: ok\n---\n", "does not match"},
		{"anchor", "---\ndescription: &a hello\n---\n", "anchors"},
		{"alias", "---\ndescription: hello\nx: *a\n---\n", "YAML"},
		{"malformed yaml", "---\ndescription: [unclosed\n---\n", "malformed"},
		{"enabled string", "---\ndescription: ok\nenabled: \"false\"\n---\n", "boolean"},
		{"bad name", "---\nname: Bad_Upper\ndescription: ok\n---\n", "valid skill name"},
		{"too long description", "---\ndescription: " + strings.Repeat("x", 1025) + "\n---\n", "description exceeds"},
		{"unterminated", "---\ndescription: ok\n", "unterminated"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := Parse([]byte(tc.data), "demo")
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("want error containing %q, got %v", tc.want, err)
			}
		})
	}
	disabled, err := Parse([]byte("---\ndescription: ok\nenabled: false\n---\n"), "demo")
	if err != nil {
		t.Fatal(err)
	}
	if disabled.Enabled {
		t.Fatal("enabled false not parsed")
	}
}

func writeSkill(t *testing.T, dir, name, body string) {
	t.Helper()
	full := filepath.Join(dir, name)
	if err := os.MkdirAll(full, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(full, "SKILL.md"), []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestDiscoverPrioritySymlinksAndDisabled(t *testing.T) {
	root := t.TempDir()
	home := t.TempDir()
	dataDir := t.TempDir()
	t.Setenv("HOME", home)
	projectAgents := filepath.Join(root, ".agents", "skills")
	projectClaude := filepath.Join(root, ".claude", "skills")
	writeSkill(t, projectAgents, "shared", "---\ndescription: project wins\n---\n")
	writeSkill(t, projectClaude, "shared", "---\nmalformed: [\n---\n")
	writeSkill(t, projectClaude, "claude-only", "---\ndescription: from claude\n---\n")
	writeSkill(t, filepath.Join(dataDir, "skills"), "data-skill", "---\ndescription: from data\nenabled: false\n---\n")
	userRoot := filepath.Join(home, ".agents", "skills")
	if err := os.MkdirAll(userRoot, 0o755); err != nil {
		t.Fatal(err)
	}
	outside := t.TempDir()
	writeSkill(t, outside, "linked", "---\ndescription: user linked\n---\n")
	if err := os.Symlink(filepath.Join(outside, "linked"), filepath.Join(userRoot, "linked")); err != nil {
		t.Fatal(err)
	}
	snaps, err := Discover(root, dataDir)
	if err != nil {
		t.Fatalf("Discover: %v", err)
	}
	got := map[string]model.SkillSnapshot{}
	for _, s := range snaps {
		got[s.Name] = s
	}
	if len(got) != 3 {
		t.Fatalf("want 3 snapshots, got %+v", snaps)
	}
	if got["shared"].Description != "project wins" || got["shared"].Source != SourceProjectAgents {
		t.Fatalf("priority failed: %+v", got["shared"])
	}
	if got["claude-only"].Description != "from claude" {
		t.Fatalf("claude source failed: %+v", got["claude-only"])
	}
	if got["linked"].Source != SourceUser || got["linked"].Dir == "" {
		t.Fatalf("user symlink failed: %+v", got["linked"])
	}
	if _, ok := got["data-skill"]; ok {
		t.Fatal("disabled skill should be excluded")
	}
}

func TestDiscoverProjectSymlinkEscapeFails(t *testing.T) {
	root := t.TempDir()
	home := t.TempDir()
	dataDir := t.TempDir()
	t.Setenv("HOME", home)
	skillsDir := filepath.Join(root, ".agents", "skills")
	if err := os.MkdirAll(skillsDir, 0o755); err != nil {
		t.Fatal(err)
	}
	outside := t.TempDir()
	writeSkill(t, outside, "escaped", "---\ndescription: nope\n---\n")
	if err := os.Symlink(filepath.Join(outside, "escaped"), filepath.Join(skillsDir, "escaped")); err != nil {
		t.Fatal(err)
	}
	if _, err := Discover(root, dataDir); err == nil || !strings.Contains(err.Error(), "escapes") {
		t.Fatalf("want escape failure, got %v", err)
	}
}

func TestDiscoverNonDirectorySourceFails(t *testing.T) {
	root := t.TempDir()
	home := t.TempDir()
	dataDir := t.TempDir()
	t.Setenv("HOME", home)
	if err := os.MkdirAll(filepath.Join(root, ".agents"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".agents", "skills"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := Discover(root, dataDir); err == nil || !strings.Contains(err.Error(), "not a directory") {
		t.Fatalf("want not-a-directory failure, got %v", err)
	}
}

func TestFormatCatalogLimit(t *testing.T) {
	list := make([]model.SkillSnapshot, 0, 20)
	for range 20 {
		list = append(list, model.SkillSnapshot{Name: "s", Description: strings.Repeat("x", 1024)})
	}
	if _, err := FormatCatalog(list); err == nil {
		t.Fatal("expected catalog size failure")
	}
}
