package api

import (
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestProjectsReadNormalAndContainment(t *testing.T) {
	env := newAPIEnv(t)
	status, raw := env.do(http.MethodPost, "/v1/projects/read", map[string]any{
		"projectId": "demo", "path": "src/main.go", "offset": 0, "limit": 0,
	}, env.token)
	if status != 200 || !strings.Contains(string(raw), `"content":"package main\n"`) {
		t.Fatalf("normal read = %d %s", status, raw)
	}
	if status, raw := env.do(http.MethodPost, "/v1/projects/read", map[string]any{
		"projectId": "missing", "path": "src/main.go",
	}, env.token); status != 404 {
		t.Fatalf("missing project read = %d %s", status, raw)
	}
	if status, _ := env.do(http.MethodPost, "/v1/projects/read", map[string]any{
		"projectId": "demo", "path": "../outside",
	}, env.token); status != 403 {
		t.Fatalf("traversal read status = %d", status)
	}

	// A symlink inside an otherwise valid project must not reach config.json or
	// any runtime file in dataDir (and must not leak provider keys).
	configPath := filepath.Join(env.dataDir, "config.json")
	if err := os.Symlink(configPath, filepath.Join(env.project, "leak-config")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(env.dataDir, filepath.Join(env.project, "leak-data")); err != nil {
		t.Fatal(err)
	}
	outside := filepath.Join(env.base, "outside-secret.txt")
	if err := os.WriteFile(outside, []byte("OUTSIDE-SECRET"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(env.project, "leak-outside")); err != nil {
		t.Fatal(err)
	}
	for _, rel := range []string{"leak-config", "leak-data/config.json", "leak-data/devices.json", "leak-outside"} {
		status, raw := env.do(http.MethodPost, "/v1/projects/read", map[string]any{
			"projectId": "demo", "path": rel,
		}, env.token)
		if status != 403 {
			t.Fatalf("symlink read %q status=%d body=%s, want 403", rel, status, raw)
		}
		for _, secret := range []string{"fake-opencode-secret-key", "fake-kimi-secret-key", "OUTSIDE-SECRET", "deviceToken"} {
			if strings.Contains(string(raw), secret) {
				t.Fatalf("read %q leaked %q: %s", rel, secret, raw)
			}
		}
	}
	// Directory listing must not traverse through a symlinked directory.
	status, raw = env.do(http.MethodPost, "/v1/projects/read", map[string]any{
		"projectId": "demo", "path": "leak-data",
	}, env.token)
	if status != 403 {
		t.Fatalf("symlink directory read status=%d body=%s", status, raw)
	}
	// A real directory still lists normally.
	status, raw = env.do(http.MethodPost, "/v1/projects/read", map[string]any{
		"projectId": "demo", "path": "src",
	}, env.token)
	if status != 200 || !strings.Contains(string(raw), `"name":"main.go"`) {
		t.Fatalf("directory read = %d %s", status, raw)
	}
}
