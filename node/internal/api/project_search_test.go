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

func searchRoute(t *testing.T, env *apiEnv, path string, body map[string]any) (int, []byte, searchResponse, []searchGrepMatch) {
	t.Helper()
	status, raw := env.do(http.MethodPost, path, body, env.token)
	var resp searchResponse
	_ = json.Unmarshal(raw, &resp)
	out := make([]searchGrepMatch, 0, len(resp.Matches))
	for _, m := range resp.Matches {
		var gm searchGrepMatch
		if err := json.Unmarshal(m, &gm); err == nil {
			out = append(out, gm)
		}
	}
	return status, raw, resp, out
}

func TestProjectSearchLiteralSemanticsAndBounds(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, ".gitignore", []byte("ignored.txt\nbuild/\n"))
	writeProjectFile(t, env.project, "a.txt", []byte("a.b literal\naxb other\n"))
	writeProjectFile(t, env.project, "src/b.txt", []byte("prefix a.b suffix\n"))
	writeProjectFile(t, env.project, "ignored.txt", []byte("a.b ignored\n"))
	writeProjectFile(t, env.project, "bin.dat", []byte("a.b\x00binary"))
	writeProjectFile(t, env.project, ".git/config", []byte("a.b git\n"))
	outside := filepath.Join(env.base, "outside.txt")
	writeProjectFile(t, env.base, "outside.txt", []byte("a.b OUTSIDE\n"))
	if err := os.Symlink(outside, filepath.Join(env.project, "escape.txt")); err != nil {
		t.Fatal(err)
	}

	status, raw, resp, matches := searchRoute(t, env, "/v1/project/search", map[string]any{
		"projectId": "demo", "query": "a.b", "maxResults": 200,
	})
	if status != 200 || resp.Truncated || len(matches) != 2 {
		t.Fatalf("literal search status=%d raw=%s matches=%+v", status, raw, matches)
	}
	for _, m := range matches {
		if m.Path == "bin.dat" || strings.HasPrefix(m.Path, ".git/") || m.Path == "escape.txt" ||
			m.Path == "ignored.txt" {
			t.Fatalf("unexpected match: %+v", m)
		}
	}
	if matches[0].Path != "a.txt" || matches[0].Line != 1 || matches[0].Column != 1 {
		t.Fatalf("first match=%+v", matches[0])
	}
	// Literal "." must not act as a regexp wildcard: "axb" is not matched.
	if strings.Contains(string(raw), "axb") {
		t.Fatalf("literal search treated dot as regexp: %s", raw)
	}

	status, _, filtered, filteredMatches := searchRoute(t, env, "/v1/project/search", map[string]any{
		"projectId": "demo", "query": "a.b", "glob": "**/*.txt", "maxResults": 1,
	})
	if status != 200 || len(filteredMatches) != 1 || !filtered.Truncated {
		t.Fatalf("literal glob filter status=%d matches=%+v", status, filteredMatches)
	}

	// Old overloaded kind/grep/glob dispatch is gone and strict decoding rejects it.
	for _, body := range []map[string]any{
		{"projectId": "demo", "kind": "grep", "query": "a.b"},
		{"projectId": "demo", "query": "x", "path": "a.txt"},
		{"projectId": "demo", "query": ""},
		{"projectId": "demo", "query": strings.Repeat("a", 513)},
		{"projectId": "demo", "query": "x", "maxResults": 201},
		{"projectId": "demo", "query": "x", "glob": "../*"},
	} {
		if status, raw := env.do(http.MethodPost, "/v1/project/search", body, env.token); status != 400 {
			t.Fatalf("bad body %v status=%d body=%s", body, status, raw)
		}
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "missing", "query": "x",
	}, env.token); status != 404 {
		t.Fatalf("missing project status=%d", status)
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/search", map[string]any{
		"projectId": "demo", "query": "x",
	}, ""); status != 401 {
		t.Fatalf("unauthenticated search status=%d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/search", nil, env.token); status != 405 {
		t.Fatalf("GET search status=%d", status)
	}
}
