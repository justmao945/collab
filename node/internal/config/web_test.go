package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWebConfigValidationAndResolution(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	cfg := baseConfig(dataDir, project)
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("absent web rejected: %v", err)
	}
	cfg.Web = &WebConfig{
		Search: &WebSearchConfig{Provider: " brave ", APIKey: "  ${BRAVE_KEY}  "},
		Fetch:  &WebFetchConfig{Enabled: true},
	}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("valid web rejected: %v", err)
	}
	if cfg.Web.Search.Provider != "brave" || cfg.Web.Search.APIKey != "${BRAVE_KEY}" {
		t.Fatalf("web not trimmed: %+v", cfg.Web.Search)
	}
	t.Setenv("BRAVE_KEY", "resolved-secret")
	if got := cfg.Web.Search.ResolveAPIKey(); got != "resolved-secret" {
		t.Fatalf("resolved env key = %q", got)
	}
	if !cfg.Web.SearchEnabled() || !cfg.Web.FetchEnabled() {
		t.Fatal("enabled helpers false")
	}
	plain := &WebSearchConfig{Provider: "tavily", APIKey: "plain-key"}
	if got := plain.ResolveAPIKey(); got != "plain-key" {
		t.Fatalf("plain key = %q", got)
	}

	bad := []*WebConfig{
		{Search: &WebSearchConfig{Provider: "duckduckgo"}},
		{Search: &WebSearchConfig{Provider: "brave"}},
		{Search: &WebSearchConfig{Provider: "searxng"}},
		{Search: &WebSearchConfig{Provider: "searxng", Endpoint: "http://example.com"}},
		{Search: &WebSearchConfig{Provider: "searxng", Endpoint: "ftp://example.com"}},
		{Search: &WebSearchConfig{Provider: "searxng", Endpoint: "https://example.com/?q=1"}},
		{Search: &WebSearchConfig{Provider: "brave", APIKey: "${bad-name}"}},
		{Search: &WebSearchConfig{Provider: "brave", APIKey: "bad\nkey"}},
		{Search: &WebSearchConfig{Provider: "brave", APIKey: strings.Repeat("k", 4097)}},
	}
	for i, web := range bad {
		c := baseConfig(dataDir, project)
		c.Web = web
		if err := ValidateNodeConfig(c, dataDir); err == nil {
			t.Fatalf("bad web case %d accepted: %+v", i, web)
		}
	}
	loopback := baseConfig(dataDir, project)
	loopback.Web = &WebConfig{Search: &WebSearchConfig{Provider: "searxng", Endpoint: "http://127.0.0.1:8080/"}}
	if err := ValidateNodeConfig(loopback, dataDir); err != nil {
		t.Fatalf("loopback searxng rejected: %v", err)
	}
	if loopback.Web.Search.Endpoint != "http://127.0.0.1:8080" {
		t.Fatalf("endpoint = %q", loopback.Web.Search.Endpoint)
	}
}

func TestWebConfigStrictDecodeAndBootstrapOmission(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	prefix := `{"version":1,"nodeId":"node-1","nodeName":"test node","listen":"127.0.0.1:7443","projects":[{"id":"p0","root":"` + project + `"}],"providerKeys":{},"web":`
	cases := []string{
		`{"unknown":true}`,
		`{"search":{"provider":"brave","apiKey":"k","unknown":true}}`,
		`{"fetch":{"enabled":true,"unknown":true}}`,
	}
	for _, tc := range cases {
		if err := os.WriteFile(filepath.Join(dataDir, "config.json"), []byte(prefix+tc+"}"), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := LoadNodeConfig(dataDir); err == nil || !strings.Contains(err.Error(), "unknown") {
			t.Fatalf("unknown web key %s err=%v", tc, err)
		}
	}
	home := mkdir(t, filepath.Join(t.TempDir(), "home"))
	t.Setenv("HOME", home)
	freshDir := mkdir(t, filepath.Join(home, ".local", "share", "collab"))
	cfg, fresh, err := LoadOrBootstrap(freshDir)
	if err != nil || !fresh || cfg.Web != nil {
		t.Fatalf("bootstrap web = %+v fresh=%v err=%v", cfg.Web, fresh, err)
	}
	raw, err := os.ReadFile(filepath.Join(freshDir, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), `"web"`) {
		t.Fatalf("fresh config should omit web: %s", raw)
	}
}
