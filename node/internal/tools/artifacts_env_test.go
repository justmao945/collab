package tools

import (
	"context"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestBashArtifactsDirEnvironment(t *testing.T) {
	root := t.TempDir()
	artifactsDir := filepath.Join(t.TempDir(), "artifacts", "worker-1")
	limits := DefaultLimits()
	limits.CommandTimeout = 5 * time.Second
	reg, err := NewWithOptions(root, limits, Options{ArtifactsDir: artifactsDir})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reg.Close() })
	t.Setenv("COLLAB_OPENCODE_GO_API_KEY", "node-secret-key")
	t.Setenv("COLLAB_ARTIFACTS_DIR", "/parent/should/not/leak")

	body, _ := runTool(t, reg, context.Background(), "bash", map[string]any{
		"command": "printf '%s\\n' \"$COLLAB_ARTIFACTS_DIR\"; env | grep -c '^COLLAB_ARTIFACTS_DIR='; env | grep -E 'node-secret-key|COLLAB_OPENCODE|/parent/should' || printf clean",
	})
	if body["ok"] != true {
		t.Fatalf("bash = %v", body)
	}
	lines := strings.Split(strings.TrimSpace(body["stdout"].(string)), "\n")
	if len(lines) != 3 || lines[0] != artifactsDir || lines[1] != "1" || lines[2] != "clean" {
		t.Fatalf("env stdout = %q", body["stdout"])
	}

	// Without Options.ArtifactsDir the variable is absent even if the Node
	// environment defines it.
	plain, err := New(root, DefaultLimits())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = plain.Close() })
	body, _ = runTool(t, plain, context.Background(), "bash", map[string]any{
		"command": "env | grep '^COLLAB_ARTIFACTS_DIR=' || printf absent",
	})
	if strings.TrimSpace(body["stdout"].(string)) != "absent" {
		t.Fatalf("unexpected artifacts env without options: %v", body)
	}
}
