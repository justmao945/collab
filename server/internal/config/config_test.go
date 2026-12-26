package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeConfig(t *testing.T, dir, body string) string {
	t.Helper()
	p := filepath.Join(dir, "server.json")
	if err := os.WriteFile(p, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

func baseConfig(t *testing.T, dir string) string {
	t.Helper()
	project := filepath.Join(dir, "project")
	if err := os.MkdirAll(project, 0o755); err != nil {
		t.Fatal(err)
	}
	return `{
  "name": "test server",
  "listen": "127.0.0.1:7443",
  "dataDir": "data",
  "projects": [
    {"id": "demo", "name": "Demo", "root": ` + quoteJSON(project) + `}
  ],
  "models": [
    {"alias": "m1", "name": "Model One", "provider": "acme", "modelId": "m1-pro", "efforts": ["low", "high"], "defaultEffort": "low", "maxToolPolicy": "read_write"}
  ]
}`
}

func quoteJSON(s string) string {
	return `"` + strings.ReplaceAll(strings.ReplaceAll(s, `\`, `\\`), `"`, `\"`) + `"`
}

func TestLoadDefaultsAndValidation(t *testing.T) {
	dir := t.TempDir()
	path := writeConfig(t, dir, baseConfig(t, dir))
	cfg, err := Load(path)
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Listen != "127.0.0.1:7443" || cfg.PublicOrigin != "https://127.0.0.1:7443" {
		t.Fatalf("unexpected origin/listen: %q %q", cfg.PublicOrigin, cfg.Listen)
	}
	if !filepath.IsAbs(cfg.DataDir) || !strings.HasSuffix(cfg.DataDir, "/data") {
		t.Fatalf("dataDir not resolved: %q", cfg.DataDir)
	}
	if cfg.Admin.Mode != AdminModeLoopback {
		t.Fatalf("default admin mode = %q", cfg.Admin.Mode)
	}
	if cfg.Projects[0].MaxWorkers != 2 || cfg.Projects[0].AllowWrite {
		t.Fatalf("insecure project defaults: %+v", cfg.Projects[0])
	}
	if cfg.Models[0].MaxToolPolicy != "read_write" {
		t.Fatalf("maxToolPolicy = %q", cfg.Models[0].MaxToolPolicy)
	}
	if cfg.Limits.StartTimeoutSeconds != 90 || cfg.Limits.EventRetention != 5000 {
		t.Fatalf("limits defaults wrong: %+v", cfg.Limits)
	}
}

func TestNonLoopbackRequiresTokenAdmin(t *testing.T) {
	dir := t.TempDir()
	body := strings.Replace(baseConfig(t, dir), `"127.0.0.1:7443"`, `"0.0.0.0:7443"`, 1)
	path := writeConfig(t, dir, body)
	if _, err := Load(path); err == nil || !strings.Contains(err.Error(), "publicOrigin") {
		// deriving origin from 0.0.0.0 fails first
		t.Fatalf("expected publicOrigin error, got %v", err)
	}
	body = strings.Replace(body, `"dataDir": "data"`, `"publicOrigin": "https://collab.example:7443", "dataDir": "data"`, 1)
	path = writeConfig(t, dir, body)
	if _, err := Load(path); err == nil || !strings.Contains(err.Error(), "admin.mode") {
		t.Fatalf("expected admin mode error, got %v", err)
	}
	body = strings.Replace(body, `"dataDir": "data"`, `"admin": {"mode": "token", "token": "0123456789abcdef"}, "dataDir": "data"`, 1)
	path = writeConfig(t, dir, body)
	if _, err := Load(path); err != nil {
		t.Fatalf("token mode load: %v", err)
	}
}

func TestRejectsPathTraversalRootsAndRelativeRoot(t *testing.T) {
	dir := t.TempDir()
	body := strings.Replace(baseConfig(t, dir), `"root": "`+filepath.Join(dir, "project")+`"`, `"root": "relative/path"`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("relative root accepted")
	}
}

func TestRejectsUnknownFieldsAndInvalidModels(t *testing.T) {
	dir := t.TempDir()
	body := strings.Replace(baseConfig(t, dir), `"name": "test server"`, `"name": "test server", "bogus": 1`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("unknown field accepted")
	}
	body = strings.Replace(baseConfig(t, dir), `"efforts": ["low", "high"]`, `"efforts": ["turbo"]`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("invalid effort accepted")
	}
	body = strings.Replace(baseConfig(t, dir), `"efforts": ["low", "high"]`, `"efforts": ["low"]`, 1)
	body = strings.Replace(body, `"defaultEffort": "low"`, `"defaultEffort": "high"`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("defaultEffort outside efforts accepted")
	}
	body = strings.Replace(baseConfig(t, dir), `"maxToolPolicy": "read_write"`, `"maxToolPolicy": "yolo"`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("invalid maxToolPolicy accepted")
	}
}

func TestDuplicateProjectAndModelIDs(t *testing.T) {
	dir := t.TempDir()
	base := baseConfig(t, dir)
	// duplicate project id
	body := strings.Replace(base, `"projects": [`, `"projects": [{"id":"demo","name":"Other","root":`+quoteJSON(filepath.Join(dir, "project"))+`},`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("duplicate project id accepted")
	}
	body = strings.Replace(base, `"models": [`, `"models": [{"alias":"m1","name":"Dup","provider":"acme","modelId":"x"},`, 1)
	if _, err := Load(writeConfig(t, dir, body)); err == nil {
		t.Fatal("duplicate model alias accepted")
	}
}

func TestPolicyAndOrigins(t *testing.T) {
	if !PolicyAllows(ToolPolicyReadWrite, ToolPolicyReadWrite) || PolicyAllows(ToolPolicyReadOnly, ToolPolicyReadWrite) {
		t.Fatal("policy ordering wrong")
	}
	for _, bad := range []string{"http://x:1", "https://x:1/path", "https://u:p@x:1", "https://x:1?q=1"} {
		if _, err := parseOrigin(bad); err == nil {
			t.Fatalf("origin %q accepted", bad)
		}
	}
	got, err := parseOrigin("https://COLLAB.example:7443/")
	if err != nil || got != "https://collab.example:7443" {
		t.Fatalf("origin normalized = %q, %v", got, err)
	}
}
