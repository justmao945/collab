package tools

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func skillToolResult(t *testing.T, content string) map[string]any {
	t.Helper()
	var out map[string]any
	if err := json.Unmarshal([]byte(content), &out); err != nil {
		t.Fatalf("tool result is not JSON: %q", content)
	}
	return out
}

func TestSkillURLReadAndList(t *testing.T) {
	root := t.TempDir()
	reg, err := New(root, DefaultLimits())
	if err != nil {
		t.Fatal(err)
	}
	defer reg.Close()
	skillDir := t.TempDir()
	skillBody := "---\nname: demo\ndescription: demo skill\n---\n# Demo\nline two\n"
	if err := os.WriteFile(filepath.Join(skillDir, "SKILL.md"), []byte(skillBody), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(skillDir, "references", "deep", "deeper"), 0o755); err != nil {
		t.Fatal(err)
	}
	write := func(rel, body string) {
		p := filepath.Join(skillDir, filepath.FromSlash(rel))
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	write("references/guide.md", "guide text\n")
	write("references/deep/a.md", "a\n")
	write("references/deep/deeper/b.md", "b\n")
	sum := sha256.Sum256([]byte(skillBody))
	reg.SetSkills([]Skill{{
		Name: "demo", Source: "project:.agents/skills", Dir: skillDir, SHA256: hex.EncodeToString(sum[:]),
	}})

	out := skillToolResult(t, reg.Run(context.Background(), "read", json.RawMessage(`{"path":"skill://demo"}`)).Content)
	if out["ok"] != true || !strings.Contains(out["content"].(string), "# Demo") {
		t.Fatalf("skill read: %+v", out)
	}
	res := reg.Run(context.Background(), "read", json.RawMessage(`{"path":"skill://demo/references/guide.md"}`))
	if !strings.Contains(res.Content, "guide text") {
		t.Fatalf("resource read: %q", res.Content)
	}
	if res := reg.Run(context.Background(), "read", json.RawMessage(`{"path":"skill://unknown"}`)); !strings.Contains(res.Content, "unknown skill") {
		t.Fatalf("unknown skill: %q", res.Content)
	}
	if res := reg.Run(context.Background(), "read", json.RawMessage(`{"path":"skill://demo/../escape"}`)); res.Content == "" || !strings.Contains(res.Content, "escapes") {
		t.Fatalf("escape: %q", res.Content)
	}
	listOut := skillToolResult(t, reg.Run(context.Background(), "list", json.RawMessage(`{"path":"skill://demo"}`)).Content)
	if listOut["ok"] != true {
		t.Fatalf("list failed: %+v", listOut)
	}
	entries, _ := listOut["entries"].([]any)
	names := map[string]bool{}
	for _, e := range entries {
		m := e.(map[string]any)
		names[m["name"].(string)] = true
	}
	if !names["SKILL.md"] || !names["references/guide.md"] || !names["references/deep/a.md"] {
		t.Fatalf("list entries missing: %+v", names)
	}
	if names["references/deep/deeper/b.md"] {
		t.Fatalf("depth > 3 should not be listed: %+v", names)
	}
	if listOut["truncated"] != false {
		t.Fatalf("unexpected truncation: %+v", listOut)
	}

	if err := os.WriteFile(filepath.Join(skillDir, "SKILL.md"), []byte(skillBody+"changed\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	changed := reg.Run(context.Background(), "read", json.RawMessage(`{"path":"skill://demo"}`))
	if !strings.Contains(changed.Content, "changed since the worker started") || strings.Contains(changed.Content, "# Demo") {
		t.Fatalf("hash mismatch must not return new content: %q", changed.Content)
	}
}

func TestSkillURLListDepthAndCap(t *testing.T) {
	root := t.TempDir()
	reg, err := New(root, DefaultLimits())
	if err != nil {
		t.Fatal(err)
	}
	defer reg.Close()
	skillDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(skillDir, "SKILL.md"), []byte("x"), 0o644); err != nil {
		t.Fatal(err)
	}
	for i := range 210 {
		rel := filepath.Join("many", "file-"+pad3(i)+".txt")
		p := filepath.Join(skillDir, rel)
		if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(p, []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	reg.SetSkills([]Skill{{Name: "demo", Source: "project:.agents/skills", Dir: skillDir, SHA256: "x"}})
	out := skillToolResult(t, reg.Run(context.Background(), "list", json.RawMessage(`{"path":"skill://demo"}`)).Content)
	if out["ok"] != true || out["truncated"] != true {
		t.Fatalf("expected truncated list: %+v", out)
	}
	entries := out["entries"].([]any)
	if len(entries) != 200 {
		t.Fatalf("want 200 entries, got %d", len(entries))
	}
}

func pad3(i int) string {
	return string([]byte{byte('0' + i/100), byte('0' + (i/10)%10), byte('0' + i%10)})
}
