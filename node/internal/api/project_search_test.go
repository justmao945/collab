package api

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

type searchResponse struct {
	Matches   []json.RawMessage `json:"matches"`
	Truncated bool              `json:"truncated"`
}

func writeProjectFile(t *testing.T, root, rel string, data []byte) {
	t.Helper()
	p := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, data, 0o600); err != nil {
		t.Fatal(err)
	}
}

func searchGrep(t *testing.T, env *apiEnv, body map[string]any) (int, searchResponse, []searchGrepMatch) {
	t.Helper()
	status, raw := env.do(http.MethodPost, "/v1/project/search", body, env.token)
	var resp searchResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatalf("decode search response %s: %v", raw, err)
	}
	out := make([]searchGrepMatch, 0, len(resp.Matches))
	for _, m := range resp.Matches {
		var gm searchGrepMatch
		if err := json.Unmarshal(m, &gm); err != nil {
			t.Fatalf("decode match %s: %v", m, err)
		}
		out = append(out, gm)
	}
	return status, resp, out
}

func TestProjectSearchGrepSemantics(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, ".gitignore", []byte("ignored.txt\nbuild/\n*.log\n/rootonly.txt\n!keep.log\n"))
	writeProjectFile(t, env.project, "keep.txt", []byte("needle here\n"))
	writeProjectFile(t, env.project, "keep.log", []byte("needle keptlog\n"))
	writeProjectFile(t, env.project, "src/main.go", []byte("package main\nvar needle = 1\n"))
	writeProjectFile(t, env.project, "sub/keep.txt", []byte("prefix needle suffix\n"))
	writeProjectFile(t, env.project, "sub/rootonly.txt", []byte("needle subrootonly\n"))
	writeProjectFile(t, env.project, "ignored.txt", []byte("needle ignored\n"))
	writeProjectFile(t, env.project, "sub/ignored.txt", []byte("needle ignored nested\n"))
	writeProjectFile(t, env.project, "build/out.txt", []byte("needle build\n"))
	writeProjectFile(t, env.project, "app.log", []byte("needle log\n"))
	writeProjectFile(t, env.project, "rootonly.txt", []byte("needle rootonly\n"))
	writeProjectFile(t, env.project, "bin.dat", []byte("needle\x00binary"))
	writeProjectFile(t, env.project, "invalid_utf8.txt", []byte{'n', 'e', 'e', 'd', 'l', 'e', 0xff})
	writeProjectFile(t, env.project, ".git/needle.txt", []byte("needle git\n"))

	outsideDir := filepath.Join(env.base, "outside-dir")
	writeProjectFile(t, env.base, "outside-secret.txt", []byte("needle OUTSIDE\n"))
	writeProjectFile(t, outsideDir, "leak.txt", []byte("needle OUTSIDE-DIR\n"))
	if err := os.Symlink(filepath.Join(env.base, "outside-secret.txt"), filepath.Join(env.project, "escape.txt")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideDir, filepath.Join(env.project, "escape-dir")); err != nil {
		t.Fatal(err)
	}

	status, resp, matches := searchGrep(t, env, map[string]any{
		"projectId": "demo", "kind": "grep", "query": "needle", "maxResults": 200,
	})
	if status != 200 || resp.Truncated {
		t.Fatalf("search status=%d truncated=%v", status, resp.Truncated)
	}
	paths := make([]string, 0, len(matches))
	for _, m := range matches {
		paths = append(paths, m.Path)
		if strings.Contains(m.Preview, "OUTSIDE") {
			t.Fatalf("symlink escape leaked: %+v", m)
		}
		if strings.Contains(m.Path, "escape") || strings.Contains(m.Path, "bin.dat") ||
			strings.Contains(m.Path, "invalid_utf8") || strings.HasPrefix(m.Path, ".git/") {
			t.Fatalf("unexpected match: %+v", m)
		}
	}
	want := []string{"keep.log", "keep.txt", "src/main.go", "sub/keep.txt", "sub/rootonly.txt"}
	if strings.Join(paths, ",") != strings.Join(want, ",") {
		t.Fatalf("paths=%v want=%v", paths, want)
	}
	for _, m := range matches {
		if m.Path == "sub/keep.txt" && (m.Line != 1 || m.Column != 8 || m.Preview != "prefix needle suffix") {
			t.Fatalf("sub/keep.txt match=%+v", m)
		}
		if m.Path == "src/main.go" && m.Line != 2 {
			t.Fatalf("src/main.go match=%+v", m)
		}
	}

	// Case-sensitive: uppercase does not match.
	writeProjectFile(t, env.project, "case.txt", []byte("NEEDLE\n"))
	_, _, caseMatches := searchGrep(t, env, map[string]any{
		"projectId": "demo", "kind": "grep", "query": "NEEDLE",
	})
	if len(caseMatches) != 1 || caseMatches[0].Path != "case.txt" {
		t.Fatalf("case matches=%+v", caseMatches)
	}

	// Glob path filter restricts searched files.
	status, _, filtered := searchGrep(t, env, map[string]any{
		"projectId": "demo", "kind": "grep", "query": "needle", "glob": "**/*.go",
	})
	if status != 200 || len(filtered) != 1 || filtered[0].Path != "src/main.go" {
		t.Fatalf("filtered status=%d matches=%+v", status, filtered)
	}

	// maxResults truncation.
	status, resp, truncated := searchGrep(t, env, map[string]any{
		"projectId": "demo", "kind": "grep", "query": "needle", "maxResults": 2,
	})
	if status != 200 || !resp.Truncated || len(truncated) != 2 {
		t.Fatalf("truncated status=%d truncated=%v matches=%d", status, resp.Truncated, len(truncated))
	}
}

func TestProjectSearchPreviewColumnAndGlob(t *testing.T) {
	env := newAPIEnv(t)
	longLine := strings.Repeat("a", 300) + "needle" + strings.Repeat("b", 50)
	writeProjectFile(t, env.project, "long.txt", []byte(longLine+"\n"))
	status, resp, matches := searchGrep(t, env, map[string]any{
		"projectId": "demo", "kind": "grep", "query": "needle",
	})
	if status != 200 || resp.Truncated || len(matches) != 1 {
		t.Fatalf("long search status=%d truncated=%v matches=%d", status, resp.Truncated, len(matches))
	}
	m := matches[0]
	if m.Line != 1 || m.Column != 301 || len([]rune(m.Preview)) != 200 || strings.Contains(m.Preview, "needle") {
		t.Fatalf("long match=%+v previewLen=%d", m, len([]rune(m.Preview)))
	}

	for _, rel := range []string{"a.txt", "b.txt", "src/c.txt"} {
		writeProjectFile(t, env.project, rel, []byte("x\n"))
	}
	status, raw := env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "demo", "kind": "glob", "query": "**/*.txt", "maxResults": 1,
	}, env.token)
	var tr searchResponse
	if err := json.Unmarshal(raw, &tr); err != nil {
		t.Fatalf("decode glob response: %v", err)
	}
	if status != 200 || !tr.Truncated || len(tr.Matches) != 1 {
		t.Fatalf("glob truncated status=%d resp=%s", status, raw)
	}
	var first map[string]any
	if err := json.Unmarshal(tr.Matches[0], &first); err != nil {
		t.Fatal(err)
	}
	if len(first) != 1 || first["path"] != "a.txt" {
		t.Fatalf("glob match must be path-only: %v", first)
	}

	status, raw = env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "demo", "kind": "glob", "query": "src/*.txt", "maxResults": 50,
	}, env.token)
	var globAll searchResponse
	if err := json.Unmarshal(raw, &globAll); err != nil {
		t.Fatal(err)
	}
	if status != 200 || globAll.Truncated || len(globAll.Matches) != 1 {
		t.Fatalf("glob src status=%d raw=%s", status, raw)
	}
	var srcMatch map[string]any
	_ = json.Unmarshal(globAll.Matches[0], &srcMatch)
	if srcMatch["path"] != "src/c.txt" {
		t.Fatalf("glob src match=%v", srcMatch)
	}
}

func TestProjectSearchValidationAndAuth(t *testing.T) {
	env := newAPIEnv(t)
	if status, _ := env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "demo", "kind": "grep", "query": "x",
	}, ""); status != 401 {
		t.Fatalf("unauthenticated search status=%d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/search", nil, env.token); status != 405 {
		t.Fatalf("GET search status=%d", status)
	}
	bad := []map[string]any{
		{"projectId": "demo", "kind": "other", "query": "x"},
		{"projectId": "demo", "kind": "grep", "query": ""},
		{"projectId": "demo", "kind": "grep", "query": strings.Repeat("a", 513)},
		{"projectId": "demo", "kind": "grep", "query": "("},
		{"projectId": "demo", "kind": "grep", "query": "x", "maxResults": 201},
		{"projectId": "demo", "kind": "grep", "query": "x", "maxResults": -1},
		{"projectId": "demo", "kind": "glob", "query": "*.txt", "glob": "*.go"},
		{"projectId": "demo", "kind": "grep", "query": "x", "extra": true},
	}
	for _, body := range bad {
		if status, raw := env.do(http.MethodPost, "/v1/project/search", body, env.token); status != 400 {
			t.Fatalf("bad body %v status=%d body=%s", body, status, raw)
		}
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "missing", "kind": "grep", "query": "x",
	}, env.token); status != 404 {
		t.Fatalf("missing project status=%d", status)
	}
}
