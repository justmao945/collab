package config

import (
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"collab/node/internal/provider"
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

func TestDeriveLANEndpoint(t *testing.T) {
	one := func() ([]string, error) { return []string{"192.168.1.5"}, nil }
	none := func() ([]string, error) { return nil, nil }
	many := func() ([]string, error) { return []string{"192.168.1.5", "10.0.0.8"}, nil }
	endpoint, err := DeriveLANEndpoint("192.168.1.9:7443", nil)
	if err != nil || endpoint != "ws://192.168.1.9:7443" {
		t.Fatalf("specific endpoint = %q err=%v", endpoint, err)
	}
	endpoint, err = DeriveLANEndpoint("[fe80::1]:7443", nil)
	if err != nil || endpoint != "ws://[fe80::1]:7443" {
		t.Fatalf("IPv6 endpoint = %q err=%v", endpoint, err)
	}
	endpoint, err = DeriveLANEndpoint("0.0.0.0:7443", one)
	if err != nil || endpoint != "ws://192.168.1.5:7443" {
		t.Fatalf("wildcard single endpoint = %q err=%v", endpoint, err)
	}
	for _, wildcard := range []string{"[::0]:7443", "[0:0:0:0:0:0:0:0]:7443"} {
		endpoint, err = DeriveLANEndpoint(wildcard, one)
		if err != nil || endpoint != "ws://192.168.1.5:7443" {
			t.Fatalf("IPv6 wildcard %s endpoint = %q err=%v", wildcard, endpoint, err)
		}
		if _, err := DeriveLANEndpoint(wildcard, none); err == nil || !strings.Contains(err.Error(), "no suitable") {
			t.Fatalf("IPv6 wildcard %s zero candidates err = %v", wildcard, err)
		}
	}
	if _, err := DeriveLANEndpoint("0.0.0.0:7443", none); err == nil || !strings.Contains(err.Error(), "no suitable") {
		t.Fatalf("zero candidates err = %v", err)
	}
	if _, err := DeriveLANEndpoint(":7443", many); err == nil || !strings.Contains(err.Error(), "multiple") {
		t.Fatalf("multiple candidates err = %v", err)
	}
}

func TestFixedBuiltins(t *testing.T) {
	ag := ResolveAgents(nil, nil)
	if len(ag) != 6 {
		t.Fatalf("agents = %+v", ag)
	}
	wantOrder := []string{"small", "omp-small", "good", "omp-good", "slow", "omp-slow"}
	for i, id := range wantOrder {
		if ag[i].ID != id || ag[i].Revision != AgentRevision {
			t.Fatalf("agent[%d] = %+v, want id %s", i, ag[i], id)
		}
	}
	small, ompSmall, good, ompGood, slow, ompSlow := ag[0], ag[1], ag[2], ag[3], ag[4], ag[5]
	if small.ID != "small" || small.Name != "Small Worker" || small.Tier != "small" || small.Executor != "builtin" ||
		small.Provider != "opencode-go" || small.ModelAlias != "deepseek-v4.1-flash" ||
		small.ModelName != "DeepSeek V4.1 Flash" || small.ModelID != "deepseek-v4.1-flash" ||
		small.Effort != "low" || small.Role != "" || small.Prompt != smallPrompt ||
		small.IntendedUse != "Trivial mechanical single-step tasks: renames, boilerplate, and quick lookups" {
		t.Fatalf("small agent = %+v", small)
	}
	if good.Name != "Good Worker" || good.Tier != "good" || good.Executor != "builtin" ||
		good.Provider != "opencode-go" || good.ModelAlias != "deepseek-v4.1-flash" ||
		good.ModelName != "DeepSeek V4.1 Flash" || good.ModelID != "deepseek-v4.1-flash" ||
		good.Effort != "high" || good.Role != "" || good.Prompt != goodPrompt ||
		good.IntendedUse != "Default for most tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs" {
		t.Fatalf("good agent = %+v", good)
	}
	if slow.Name != "Slow Worker" || slow.Tier != "slow" || slow.Executor != "builtin" ||
		slow.Provider != "kimi-code" || slow.ModelAlias != "k3.1-pro" ||
		slow.ModelName != "Kimi K3.1 Pro" || slow.ModelID != "k3.1-pro" ||
		slow.Effort != "max" || slow.Role != "" || slow.Prompt != slowPrompt ||
		slow.IntendedUse != "Advisor/reviewer and designer: complex analysis, system and UI design, architecture and plan/diff review" {
		t.Fatalf("slow agent = %+v", slow)
	}
	ompSuffix := "; run by omp with the desktop omp configuration, tools, skills, and MCP"
	for _, tc := range []struct {
		agent AgentDef
		id    string
		name  string
		role  string
		desc  string
		prom  string
	}{
		{ompSmall, "omp-small", "omp Small", "smol", "Trivial mechanical single-step tasks: renames, boilerplate, and quick lookups" + ompSuffix, smallPrompt},
		{ompGood, "omp-good", "omp Good", "task", "Default for most tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs" + ompSuffix, goodPrompt},
		{ompSlow, "omp-slow", "omp Slow", "slow", "Advisor/reviewer and designer: complex analysis, system and UI design, architecture and plan/diff review" + ompSuffix, slowPrompt},
	} {
		a := tc.agent
		if a.ID != tc.id || a.Name != tc.name || a.Role != tc.role || a.Executor != "omp" ||
			a.Provider != "omp" || a.ModelAlias != "omp" || a.ModelName != "omp default" ||
			a.ModelID != "" || a.Effort != "" || a.IntendedUse != tc.desc || a.Prompt != tc.prom {
			t.Fatalf("omp agent = %+v", a)
		}
	}
	for _, removed := range []string{"designer", "task", "task-kimi", "omp", "missing"} {
		if _, ok := FindAgent(ag, removed); ok {
			t.Fatalf("removed/unknown agent %q unexpectedly resolved", removed)
		}
	}
	models := map[string]ModelDef{}
	for _, m := range builtinModels {
		models[m.Alias] = m
	}
	for _, tc := range []struct {
		alias, providerID, modelID, name string
		contextWindow                    int
	}{
		{"deepseek-v4.1-flash", "opencode-go", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", 1_000_000},
		{"k3.1-pro", "kimi-code", "k3.1-pro", "Kimi K3.1 Pro", 1_048_576},
		{"k3.2-flash", "kimi-code", "k3.2-flash", "Kimi K3.2 Flash", 1_048_576},
	} {
		m, ok := models[tc.alias]
		if !ok || m.Provider != tc.providerID || m.ModelID != tc.modelID || m.Name != tc.name ||
			len(m.Efforts) != 3 || m.Efforts[0] != "low" || m.Efforts[1] != "high" || m.Efforts[2] != "max" {
			t.Fatalf("model catalog %q = %+v ok=%v", tc.alias, m, ok)
		}
		spec, ok := provider.Lookup(tc.providerID, tc.modelID)
		if !ok || spec.ContextWindow != tc.contextWindow {
			t.Fatalf("provider spec %q/%q = %+v ok=%v", tc.providerID, tc.modelID, spec, ok)
		}
	}
}

func TestValidateRelayConfigStrict(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	secret := "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
	cfg := baseConfig(dataDir, project)
	cfg.Relay = &RelayConfig{URL: "ws://relay.example:7444", Secret: secret}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("valid relay rejected: %v", err)
	}
	got, err := cfg.Relay.DecodeSecret()
	if err != nil || len(got) != 32 {
		t.Fatalf("DecodeSecret = %d err=%v", len(got), err)
	}
	for _, badURL := range []string{
		"", "http://relay.example:7444", "wss://relay.example:7444",
		"ws://relay.example", "ws://relay.example/path", "ws://relay.example/",
		"ws://relay.example:7444?x=1", "ws://relay.example:7444#frag",
		"ws://user@relay.example:7444", "ws://:7444", "ws://relay.example:0",
		"ws://relay.example:99999", "ws://bad host:7444", " ws://relay.example:7444",
	} {
		c := baseConfig(dataDir, project)
		c.Relay = &RelayConfig{URL: badURL, Secret: secret}
		if err := ValidateNodeConfig(c, dataDir); err == nil {
			t.Fatalf("relay URL %q accepted", badURL)
		}
	}
	validSecret, _ := base64.StdEncoding.DecodeString(secret)
	shortSecret := base64.StdEncoding.EncodeToString(validSecret[:31])
	longSecret := base64.StdEncoding.EncodeToString(append(append([]byte{}, validSecret...), 0x01))
	for _, badSecret := range []string{
		"", strings.TrimRight(secret, "="), shortSecret, longSecret,
		"AQEB AQEB AQEB AQEB AQEB AQEB AQEB AQEB AQE=",
		secret + "\n",
		"aqebaqebaqebaqebaqebaqebaqebaqebaqebaqebaqe=",
	} {
		c := baseConfig(dataDir, project)
		c.Relay = &RelayConfig{URL: "ws://relay.example:7444", Secret: badSecret}
		if err := ValidateNodeConfig(c, dataDir); err == nil {
			t.Fatalf("relay secret %q accepted", badSecret)
		}
	}
	// Absent relay stays valid.
	c := baseConfig(dataDir, project)
	if err := ValidateNodeConfig(c, dataDir); err != nil {
		t.Fatalf("absent relay rejected: %v", err)
	}
	// Unknown relay fields are rejected by strict config decoding.
	rawJSON := `{"version":1,"nodeId":"node-1","nodeName":"test node","listen":"127.0.0.1:7443","projects":[{"id":"p0","root":"` + project + `"}],"providerKeys":{},"relay":{"url":"ws://relay.example:7444","secret":"` + secret + `","extra":true}}`
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), []byte(rawJSON), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadNodeConfig(dataDir); err == nil {
		t.Fatal("unknown relay field accepted")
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
