package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func mkdir(t *testing.T, path string) string {
	t.Helper()
	if err := os.MkdirAll(path, 0o700); err != nil {
		t.Fatal(err)
	}
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		t.Fatal(err)
	}
	return resolved
}

func baseConfig(dataDir string, roots ...string) *NodeConfig {
	projects := []ProjectConfig{}
	for i, root := range roots {
		projects = append(projects, ProjectConfig{ID: []string{"p0", "p1", "p2"}[i], Root: root})
	}
	return &NodeConfig{
		Version: 1, NodeID: "node-1", NodeName: "test node", Listen: "127.0.0.1:7443",
		Projects: projects, ProviderKeys: map[string]string{"opencode-go": "  fake-key-1  "},
	}
}

func TestValidateNodeConfigRejectsOverlappingProjectRoots(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	child := mkdir(t, filepath.Join(dataDir, "child"))
	project := mkdir(t, filepath.Join(base, "project"))

	cases := []struct {
		name string
		root string
	}{
		{"root equals dataDir", dataDir},
		{"root ancestor of dataDir", base},
		{"root inside dataDir", child},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := baseConfig(dataDir, tc.root)
			if err := ValidateNodeConfig(cfg, dataDir); err == nil || !strings.Contains(err.Error(), "disjoint") {
				t.Fatalf("ValidateNodeConfig error = %v, want disjoint rejection", err)
			}
		})
	}
	cfg := baseConfig(dataDir, project)
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("disjoint config rejected: %v", err)
	}
	if cfg.Projects[0].Name() != filepath.Base(project) {
		t.Fatalf("derived name = %q", cfg.Projects[0].Name())
	}
	if cfg.ProviderKeys["opencode-go"] != "fake-key-1" {
		t.Fatalf("provider key not trimmed: %q", cfg.ProviderKeys["opencode-go"])
	}
}

func TestValidateNodeConfigRejectsInvalidFields(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	if err := ValidateNodeConfig(baseConfig(dataDir, project, project), dataDir); err == nil {
		t.Fatal("duplicate root accepted")
	}
	cfg := baseConfig(dataDir, project)
	cfg.Version = 2
	if err := ValidateNodeConfig(cfg, dataDir); err == nil {
		t.Fatal("wrong version accepted")
	}
	cfg = baseConfig(dataDir, project)
	cfg.ProviderKeys["unknown"] = "fake"
	if err := ValidateNodeConfig(cfg, dataDir); err == nil {
		t.Fatal("unknown provider accepted")
	}
	cfg = baseConfig(dataDir, project)
	cfg.ProviderKeys["opencode-go"] = "bad\nkey"
	if err := ValidateNodeConfig(cfg, dataDir); err == nil {
		t.Fatal("newline in provider key accepted")
	}
	cfg = baseConfig(dataDir, project)
	cfg.ProviderKeys = map[string]string{"opencode-go": "", "kimi-code": "   "}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("empty provider keys rejected: %v", err)
	}
	if len(cfg.ProviderKeys) != 0 {
		t.Fatalf("empty provider keys not normalized out: %v", cfg.ProviderKeys)
	}
	cfg = baseConfig(dataDir, project)
	cfg.ProviderKeys["opencode-go"] = strings.Repeat("k", 8193)
	if err := ValidateNodeConfig(cfg, dataDir); err == nil {
		t.Fatal("overlong provider key accepted")
	}
}

func TestLoadOrBootstrapFirstRunAndStability(t *testing.T) {
	home := mkdir(t, filepath.Join(t.TempDir(), "home"))
	t.Setenv("HOME", home)
	dataDir := mkdir(t, filepath.Join(home, ".local", "share", "collab"))

	cfg, fresh, err := LoadOrBootstrap(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if !fresh || cfg.Version != 1 || cfg.NodeID == "" || cfg.NodeName == "" || cfg.Listen != DefaultDeviceListen {
		t.Fatalf("bootstrap config = %+v fresh=%v", cfg, fresh)
	}
	if len(cfg.Projects) != 1 || cfg.Projects[0].ID != "default" || cfg.Projects[0].Root != filepath.Join(home, "Collab") {
		t.Fatalf("default project = %+v", cfg.Projects)
	}
	if info, err := os.Stat(filepath.Join(home, "Collab")); err != nil || info.Mode().Perm() != 0o700 {
		t.Fatalf("default workspace = %v err=%v", info, err)
	}
	if len(cfg.ProviderKeys) != 0 {
		t.Fatalf("default providerKeys = %v", cfg.ProviderKeys)
	}
	raw, err := os.ReadFile(filepath.Join(dataDir, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), "publicOrigin") || strings.Contains(string(raw), "limits") {
		t.Fatalf("config contains removed fields: %s", raw)
	}
	if info, _ := os.Stat(filepath.Join(dataDir, "config.json")); info.Mode().Perm() != 0o600 {
		t.Fatalf("config mode = %v", info.Mode().Perm())
	}
	// Existing config is never rewritten on subsequent startup.
	cfg.NodeName = "edited offline"
	edited, _ := jsonMarshalConfig(t, cfg)
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), edited, 0o600); err != nil {
		t.Fatal(err)
	}
	loaded, fresh, err := LoadOrBootstrap(dataDir)
	if err != nil || fresh || loaded.NodeID != cfg.NodeID || loaded.NodeName != "edited offline" {
		t.Fatalf("reload = %+v fresh=%v err=%v", loaded, fresh, err)
	}
	// Missing config with authoritative state must fail instead of minting a new nodeId.
	if err := os.Remove(filepath.Join(dataDir, "config.json")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir, "devices.json"), []byte(`{"version":1,"nodeId":"x","devices":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := LoadOrBootstrap(dataDir); err == nil {
		t.Fatal("missing config with devices.json accepted")
	}
	// Unsafe pre-existing ~/Collab leaves projects empty but still bootstraps.
	home2 := mkdir(t, filepath.Join(t.TempDir(), "home2"))
	t.Setenv("HOME", home2)
	dataDir2 := mkdir(t, filepath.Join(home2, ".local", "share", "collab"))
	if err := os.Symlink("/tmp", filepath.Join(home2, "Collab")); err != nil {
		t.Fatal(err)
	}
	cfg2, fresh, err := LoadOrBootstrap(dataDir2)
	if err != nil || !fresh || len(cfg2.Projects) != 0 {
		t.Fatalf("unsafe default workspace bootstrap = %+v fresh=%v err=%v", cfg2, fresh, err)
	}
}

func jsonMarshalConfig(t *testing.T, cfg *NodeConfig) ([]byte, error) {
	t.Helper()
	raw, err := json.Marshal(cfg)
	if err != nil {
		t.Fatal(err)
	}
	return append(raw, '\n'), err
}

func TestDerivePairingOrigin(t *testing.T) {
	one := func() ([]string, error) { return []string{"192.168.1.5"}, nil }
	none := func() ([]string, error) { return nil, nil }
	many := func() ([]string, error) { return []string{"192.168.1.5", "10.0.0.8"}, nil }
	origin, err := DerivePairingOrigin("192.168.1.9:7443", nil)
	if err != nil || origin != "http://192.168.1.9:7443" {
		t.Fatalf("specific origin = %q err=%v", origin, err)
	}
	origin, err = DerivePairingOrigin("[fe80::1]:7443", nil)
	if err != nil || origin != "http://[fe80::1]:7443" {
		t.Fatalf("IPv6 origin = %q err=%v", origin, err)
	}
	origin, err = DerivePairingOrigin("0.0.0.0:7443", one)
	if err != nil || origin != "http://192.168.1.5:7443" {
		t.Fatalf("wildcard single origin = %q err=%v", origin, err)
	}
	for _, wildcard := range []string{"[::0]:7443", "[0:0:0:0:0:0:0:0]:7443"} {
		origin, err = DerivePairingOrigin(wildcard, one)
		if err != nil || origin != "http://192.168.1.5:7443" {
			t.Fatalf("IPv6 wildcard %s origin = %q err=%v", wildcard, origin, err)
		}
		if _, err := DerivePairingOrigin(wildcard, none); err == nil || !strings.Contains(err.Error(), "no suitable") {
			t.Fatalf("IPv6 wildcard %s zero candidates err = %v", wildcard, err)
		}
	}
	if _, err := DerivePairingOrigin("0.0.0.0:7443", none); err == nil || !strings.Contains(err.Error(), "no suitable") {
		t.Fatalf("zero candidates err = %v", err)
	}
	if _, err := DerivePairingOrigin(":7443", many); err == nil || !strings.Contains(err.Error(), "multiple") {
		t.Fatalf("multiple candidates err = %v", err)
	}
}

func TestFixedBuiltins(t *testing.T) {
	ag := BuiltinAgents()
	if len(ag) != 1 {
		t.Fatalf("agents = %+v", ag)
	}
	task := ag[0]
	if task.ID != "task" || task.Name != "General Worker" || task.Provider != "opencode-go" ||
		task.ModelAlias != "deepseek-v4.1-flash" || task.ModelName != "DeepSeek V4.1 Flash" ||
		task.Effort != "max" || task.Prompt == "" {
		t.Fatalf("task agent = %+v", task)
	}
	if _, ok := LookupAgent("designer"); ok {
		t.Fatal("removed designer agent still has an alias")
	}
	if _, ok := LookupAgent("missing"); ok {
		t.Fatal("unknown agent lookup unexpectedly succeeded")
	}
	kimi := false
	for _, m := range BuiltinModels() {
		if m.DefaultEffort != "max" {
			t.Fatalf("model default effort = %+v", m)
		}
		if m.Alias == "k3.1-pro" && m.Provider == "kimi-code" && m.ModelID == "k3.1-pro" {
			kimi = true
		}
	}
	if !kimi {
		t.Fatal("fixed Kimi model definition should remain available internally")
	}
}

func TestValidateNodeConfigCanonicalizesSymlinkRootsAndRejectsDataDirLinks(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	linkRoot := filepath.Join(base, "project-link")
	if err := os.Symlink(project, linkRoot); err != nil {
		t.Fatal(err)
	}
	cfg := baseConfig(dataDir, linkRoot)
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("symlink root canonicalization failed: %v", err)
	}
	if cfg.Projects[0].Root != project {
		t.Fatalf("symlink root stayed %q, want canonical %q", cfg.Projects[0].Root, project)
	}
	dataLink := filepath.Join(base, "data-link")
	if err := os.Symlink(dataDir, dataLink); err != nil {
		t.Fatal(err)
	}
	bad := baseConfig(dataDir, dataLink)
	if err := ValidateNodeConfig(bad, dataDir); err == nil || !strings.Contains(err.Error(), "disjoint") {
		t.Fatalf("symlink-to-dataDir root accepted: %v", err)
	}
}
