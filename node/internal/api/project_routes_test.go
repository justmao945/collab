package api

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestProjectGrepRouteRegexAndStrictDecode(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, "a.txt", []byte("alpha 123\nbeta\n"))
	writeProjectFile(t, env.project, "src/main.go", []byte("package main\nvar needle = 1\n"))
	status, raw, resp, matches := searchRoute(t, env, "/v1/project/grep", map[string]any{
		"projectId": "demo", "query": "n[a-z]+e", "glob": "**/*.go",
	})
	if status != 200 || resp.Truncated || len(matches) != 1 || matches[0].Path != "src/main.go" {
		t.Fatalf("grep status=%d raw=%s matches=%+v", status, raw, matches)
	}
	if matches[0].Line != 2 || matches[0].Column != 5 {
		t.Fatalf("grep match=%+v", matches[0])
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/grep", map[string]any{
		"projectId": "demo", "query": "(",
	}, env.token); status != 400 {
		t.Fatalf("invalid regexp status=%d", status)
	}
	for _, body := range []map[string]any{
		{"projectId": "demo", "kind": "grep", "query": "x"},
		{"projectId": "demo", "query": "x", "extra": true},
		{"projectId": "", "query": "x"},
		{"projectId": "demo", "query": "x", "maxResults": -1},
	} {
		if status, raw := env.do(http.MethodPost, "/v1/project/grep", body, env.token); status != 400 {
			t.Fatalf("bad grep body %v status=%d raw=%s", body, status, raw)
		}
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/grep", nil, env.token); status != 405 {
		t.Fatalf("GET grep status=%d", status)
	}
}

func TestProjectGlobRoutePatternAndStrictDecode(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, "a.txt", []byte("x\n"))
	writeProjectFile(t, env.project, "src/c.txt", []byte("x\n"))
	writeProjectFile(t, env.project, ".git/secret.txt", []byte("x\n"))
	status, raw := env.do(http.MethodPost, "/v1/project/glob", map[string]any{
		"projectId": "demo", "pattern": "**/*.txt", "maxResults": 1,
	}, env.token)
	var resp searchResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatal(err)
	}
	if status != 200 || !resp.Truncated || len(resp.Matches) != 1 {
		t.Fatalf("glob status=%d body=%s", status, raw)
	}
	// Strict decode rejects the old query/kind shape and path escapes.
	for _, body := range []map[string]any{
		{"projectId": "demo", "query": "**/*.txt"},
		{"projectId": "demo", "pattern": "**/*.txt", "kind": "glob"},
		{"projectId": "demo", "pattern": "../*"},
		{"projectId": "demo", "pattern": "/abs/*"},
		{"projectId": "demo", "pattern": "**/*.txt", "maxResults": 201},
	} {
		if status, raw := env.do(http.MethodPost, "/v1/project/glob", body, env.token); status != 400 {
			t.Fatalf("bad glob body %v status=%d raw=%s", body, status, raw)
		}
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/glob", nil, env.token); status != 405 {
		t.Fatalf("GET glob status=%d", status)
	}
}

func TestProjectListRouteSuccessAndStrictDecode(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/project/list", map[string]any{}, env.token)
	if status != 200 || !strings.Contains(string(raw), `"id":"demo"`) {
		t.Fatalf("list status=%d raw=%s", status, raw)
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/list", map[string]any{"kind": "list"}, env.token); status != 400 {
		t.Fatalf("list extra field status=%d", status)
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/list", map[string]any{}, ""); status != 401 {
		t.Fatalf("list unauth status=%d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/list", nil, env.token); status != 405 {
		t.Fatalf("GET list status=%d", status)
	}
}

func TestProjectReadRouteSuccessEscapeAndStrictDecode(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, "file.txt", []byte("line1\nline2\n"))
	writeProjectFile(t, env.project, "bin.dat", []byte("bad\x00binary"))
	status, raw := env.do(http.MethodPost, "/v1/project/read", map[string]any{
		"projectId": "demo", "path": "file.txt", "offset": 0, "limit": 10, "nodeId": "node-1",
	}, env.token)
	var file map[string]any
	if err := json.Unmarshal(raw, &file); err != nil || status != 200 || file["kind"] != "file" {
		t.Fatalf("read file status=%d raw=%s", status, raw)
	}
	if !strings.Contains(file["content"].(string), "line1") {
		t.Fatalf("read content=%v", file["content"])
	}
	status, raw = env.do(http.MethodPost, "/v1/project/read", map[string]any{
		"projectId": "demo", "path": "src",
	}, env.token)
	var dir map[string]any
	if err := json.Unmarshal(raw, &dir); err != nil || status != 200 || dir["kind"] != "directory" {
		t.Fatalf("read dir status=%d raw=%s", status, raw)
	}
	for _, tc := range []struct {
		body   map[string]any
		status int
	}{
		{map[string]any{"projectId": "demo", "path": "../outside"}, 403},
		{map[string]any{"projectId": "demo", "path": "/etc/passwd"}, 403},
		{map[string]any{"projectId": "demo", "path": "bin.dat"}, 415},
		{map[string]any{"projectId": "demo", "path": "file.txt", "kind": "read"}, 400},
		{map[string]any{"projectId": "missing"}, 404},
	} {
		if status, raw := env.do(http.MethodPost, "/v1/project/read", tc.body, env.token); status != tc.status {
			t.Fatalf("read body %v status=%d want=%d raw=%s", tc.body, status, tc.status, raw)
		}
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/read", nil, env.token); status != 405 {
		t.Fatalf("GET read status=%d", status)
	}
}
