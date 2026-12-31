package tools

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestMultiEditAtomicityAndValidation(t *testing.T) {
	reg, root := newRegistry(t, DefaultLimits())
	ctx := context.Background()
	path := filepath.Join(root, "a.txt")
	if err := os.WriteFile(path, []byte("alpha beta gamma\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	body, out := runTool(t, reg, ctx, "edit", map[string]any{
		"path": "a.txt",
		"edits": []map[string]any{
			{"oldText": "alpha", "newText": "ALPHA"},
			{"oldText": "gamma", "newText": "GAMMA"},
		},
	})
	if body["ok"] != true || body["replacements"] != float64(2) || len(out.ChangedPaths) != 1 {
		t.Fatalf("multi edit = %v %+v", body, out)
	}
	if got, _ := os.ReadFile(path); string(got) != "ALPHA beta GAMMA\n" {
		t.Fatalf("multi edit content = %q", got)
	}
	// A failing later edit must leave the file untouched.
	body, out = runTool(t, reg, ctx, "edit", map[string]any{
		"path": "a.txt",
		"edits": []map[string]any{
			{"oldText": "ALPHA", "newText": "ONE"},
			{"oldText": "missing", "newText": "TWO"},
		},
	})
	if body["ok"] != false || len(out.ChangedPaths) != 0 {
		t.Fatalf("failed multi edit = %v %+v", body, out)
	}
	if got, _ := os.ReadFile(path); string(got) != "ALPHA beta GAMMA\n" {
		t.Fatalf("failed multi edit changed file: %q", got)
	}
	// Ambiguous oldText and mixed single+multi forms are rejected.
	body, _ = runTool(t, reg, ctx, "edit", map[string]any{
		"path":  "a.txt",
		"edits": []map[string]any{{"oldText": "A", "newText": "B"}},
	})
	if body["ok"] != false {
		t.Fatalf("ambiguous oldText accepted: %v", body)
	}
	body, _ = runTool(t, reg, ctx, "edit", map[string]any{
		"path": "a.txt", "old_string": "ALPHA", "new_string": "X",
		"edits": []map[string]any{{"oldText": "GAMMA", "newText": "Y"}},
	})
	if body["ok"] != false {
		t.Fatalf("mixed edit modes accepted: %v", body)
	}
	body, _ = runTool(t, reg, ctx, "edit", map[string]any{"path": "a.txt", "edits": []map[string]any{}})
	if body["ok"] != false {
		t.Fatalf("empty edits accepted: %v", body)
	}
	// Single edit still works.
	body, _ = runTool(t, reg, ctx, "edit", map[string]any{"path": "a.txt", "old_string": "beta", "new_string": "BETA"})
	if body["ok"] != true || body["replacements"] != float64(1) {
		t.Fatalf("single edit = %v", body)
	}
}

func TestRenameAndDeleteContainment(t *testing.T) {
	reg, root := newRegistry(t, DefaultLimits())
	ctx := context.Background()
	if err := os.MkdirAll(filepath.Join(root, ".git"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".git", "config"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "a.txt"), []byte("a"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "b.txt"), []byte("b"), 0o600); err != nil {
		t.Fatal(err)
	}
	body, out := runTool(t, reg, ctx, "rename", map[string]any{"path": "a.txt", "newPath": "nodir/moved.txt"})
	if body["ok"] != false || len(out.ChangedPaths) != 0 {
		t.Fatalf("rename into missing dir = %v", body)
	}
	body, out = runTool(t, reg, ctx, "rename", map[string]any{"path": "a.txt", "newPath": "sub/a2.txt"})
	if body["ok"] != true || len(out.ChangedPaths) != 2 {
		t.Fatalf("rename = %v %+v", body, out)
	}
	if _, err := os.Stat(filepath.Join(root, "a.txt")); !os.IsNotExist(err) {
		t.Fatal("old path still exists")
	}
	if got, _ := os.ReadFile(filepath.Join(root, "sub", "a2.txt")); string(got) != "a" {
		t.Fatalf("renamed content = %q", got)
	}
	for _, tc := range []struct {
		name string
		args map[string]any
	}{
		{"rename to existing", map[string]any{"path": "sub/a2.txt", "newPath": "b.txt"}},
		{"rename escape", map[string]any{"path": "sub/a2.txt", "newPath": "../escape.txt"}},
		{"rename absolute", map[string]any{"path": "sub/a2.txt", "newPath": "/tmp/escape.txt"}},
		{"rename .git", map[string]any{"path": "b.txt", "newPath": ".git/config"}},
		{"rename from .git", map[string]any{"path": ".git/config", "newPath": "out.txt"}},
	} {
		body, _ := runTool(t, reg, ctx, "rename", tc.args)
		if body["ok"] != false {
			t.Fatalf("%s accepted: %v", tc.name, body)
		}
	}
	if err := os.Symlink(filepath.Join(t.TempDir(), "outside"), filepath.Join(root, "link")); err != nil {
		t.Fatal(err)
	}
	body, _ = runTool(t, reg, ctx, "rename", map[string]any{"path": "link", "newPath": "link2"})
	if body["ok"] != false {
		t.Fatalf("symlink rename accepted: %v", body)
	}

	body, out = runTool(t, reg, ctx, "delete", map[string]any{"path": "b.txt"})
	if body["ok"] != true || len(out.ChangedPaths) != 1 {
		t.Fatalf("delete = %v %+v", body, out)
	}
	if _, err := os.Stat(filepath.Join(root, "b.txt")); !os.IsNotExist(err) {
		t.Fatal("deleted file still exists")
	}
	if err := os.MkdirAll(filepath.Join(root, "nonempty"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "nonempty", "x"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name string
		path string
	}{
		{"delete .git", ".git/config"},
		{"delete escape", "../outside"},
		{"delete non-empty dir", "nonempty"},
		{"delete missing", "missing.txt"},
	} {
		body, _ = runTool(t, reg, ctx, "delete", map[string]any{"path": tc.path})
		if body["ok"] != false {
			t.Fatalf("%s accepted: %v", tc.name, body)
		}
	}
}

func TestGitignoreMatcherGlobAndGrep(t *testing.T) {
	reg, root := newRegistry(t, DefaultLimits())
	ctx := context.Background()
	files := map[string]string{
		".gitignore":        "*.log\nbuild/\n!keep.log\n",
		"a.log":             "needle a\n",
		"keep.log":          "needle keep\n",
		"build/out.txt":     "needle build\n",
		"main.go":           "needle main\n",
		"sub/.gitignore":    "secret.txt\n",
		"sub/secret.txt":    "needle secret\n",
		"sub/ok.txt":        "needle ok\n",
		"sub/deep/note.log": "needle deep\n",
		"sub/deep/kept.go":  "needle kept\n",
	}
	for name, content := range files {
		full := filepath.Join(root, filepath.FromSlash(name))
		if err := os.MkdirAll(filepath.Dir(full), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(full, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	body, _ := runTool(t, reg, ctx, "glob", map[string]any{"pattern": "**/*"})
	raw, _ := jsonString(body["matches"])
	for _, hidden := range []string{"a.log", "build/out.txt", "sub/secret.txt", "sub/deep/note.log"} {
		if strings.Contains(raw, `"`+hidden+`"`) {
			t.Fatalf("glob included ignored %q: %s", hidden, raw)
		}
	}
	for _, wanted := range []string{"main.go", "keep.log", "sub/ok.txt", "sub/deep/kept.go"} {
		if !strings.Contains(raw, `"`+wanted+`"`) {
			t.Fatalf("glob missing %q: %s", wanted, raw)
		}
	}
	body, _ = runTool(t, reg, ctx, "glob", map[string]any{"pattern": "**/*", "respectGitignore": false})
	raw, _ = jsonString(body["matches"])
	if !strings.Contains(raw, `"a.log"`) || !strings.Contains(raw, `"build/out.txt"`) {
		t.Fatalf("respectGitignore=false still filtered: %s", raw)
	}
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "needle"})
	if body["ok"] != true {
		t.Fatalf("grep = %v", body)
	}
	raw, _ = jsonString(body["matches"])
	for _, hidden := range []string{"a.log", "build/out.txt", "sub/secret.txt", "sub/deep/note.log"} {
		if strings.Contains(raw, `"`+hidden+`"`) {
			t.Fatalf("grep included ignored %q: %s", hidden, raw)
		}
	}
	if !strings.Contains(raw, `"main.go"`) || !strings.Contains(raw, `"sub/ok.txt"`) || !strings.Contains(raw, `"keep.log"`) {
		t.Fatalf("grep missing expected files: %s", raw)
	}
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "needle", "respectGitignore": false})
	raw, _ = jsonString(body["matches"])
	if !strings.Contains(raw, `"sub/secret.txt"`) {
		t.Fatalf("grep respectGitignore=false: %s", raw)
	}
	// Searching a single ignored file directly honors the matcher.
	body, _ = runTool(t, reg, ctx, "grep", map[string]any{"pattern": "needle", "path": "sub/secret.txt"})
	if matches, _ := body["matches"].([]any); len(matches) != 0 {
		t.Fatalf("ignored file searched directly: %v", body)
	}
}

func jsonString(v any) (string, error) {
	b, err := json.Marshal(v)
	return string(b), err
}
