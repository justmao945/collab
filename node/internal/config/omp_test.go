package config

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestOmpConfigValidationAndDefaults(t *testing.T) {
	base := t.TempDir()
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))

	cfg := baseConfig(dataDir, project)
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("config without omp block rejected: %v", err)
	}
	cfg = baseConfig(dataDir, project)
	cfg.Omp = &OmpConfig{}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("empty omp block rejected: %v", err)
	}
	if cfg.Omp.Path != "omp" {
		t.Fatalf("default omp path = %q", cfg.Omp.Path)
	}
	cfg = baseConfig(dataDir, project)
	cfg.Omp = &OmpConfig{Path: "  /opt/omp  ", Model: "  k3.2-flash ", Thinking: " high "}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("trimmed omp block rejected: %v", err)
	}
	if cfg.Omp.Path != "/opt/omp" || cfg.Omp.Model != "k3.2-flash" || cfg.Omp.Thinking != "high" {
		t.Fatalf("omp values not trimmed: %+v", cfg.Omp)
	}
	for _, level := range []string{"off", "minimal", "low", "medium", "high", "xhigh", "max", "persistent", "auto", ""} {
		cfg = baseConfig(dataDir, project)
		cfg.Omp = &OmpConfig{Thinking: level}
		if err := ValidateNodeConfig(cfg, dataDir); err != nil {
			t.Fatalf("omp thinking %q rejected: %v", level, err)
		}
	}
	badCases := []struct {
		name string
		omp  *OmpConfig
	}{
		{"invalid thinking", &OmpConfig{Thinking: "extreme"}},
		{"path control char", &OmpConfig{Path: "omp\n"}},
		{"model control char", &OmpConfig{Model: "bad\x00model"}},
		{"thinking control char", &OmpConfig{Thinking: "high\t"}},
		{"path too long", &OmpConfig{Path: strings.Repeat("p", 1025)}},
		{"model too long", &OmpConfig{Model: strings.Repeat("m", 1025)}},
		{"thinking too long", &OmpConfig{Thinking: strings.Repeat("t", 1025)}},
	}
	for _, tc := range badCases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := baseConfig(dataDir, project)
			cfg.Omp = tc.omp
			if err := ValidateNodeConfig(cfg, dataDir); err == nil {
				t.Fatal("invalid omp config accepted")
			}
		})
	}
}

func TestLoadConfigRejectsUnknownOmpFieldsAndBootstrapOmitsBlock(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	cfg := baseConfig(dataDir, project)
	raw, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	loaded, err := LoadNodeConfig(dataDir)
	if err != nil || loaded.Omp != nil {
		t.Fatalf("existing config without omp block = %+v err=%v", loaded, err)
	}
	withOmp := `{
  "version": 1, "nodeId": "node-1", "nodeName": "test node", "listen": "127.0.0.1:7443",
  "projects": [{"id": "p0", "root": "` + project + `"}],
  "providerKeys": {},
  "omp": {"path": "omp", "unknown": true}
}`
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), []byte(withOmp), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadNodeConfig(dataDir); err == nil || !strings.Contains(err.Error(), "unknown") {
		t.Fatalf("unknown omp field err = %v", err)
	}
	home := mkdir(t, filepath.Join(t.TempDir(), "home"))
	t.Setenv("HOME", home)
	freshDir := mkdir(t, filepath.Join(home, ".local", "share", "collab"))
	fresh, isFresh, err := LoadOrBootstrap(freshDir)
	if err != nil || !isFresh || fresh.Omp != nil {
		t.Fatalf("fresh bootstrap omp = %+v fresh=%v err=%v", fresh.Omp, isFresh, err)
	}
	rawFresh, err := os.ReadFile(filepath.Join(freshDir, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(rawFresh), `"omp"`) {
		t.Fatalf("fresh config.json should omit omp block: %s", rawFresh)
	}
}

func TestResolveOmpBinaryAndHelpers(t *testing.T) {
	if OmpBinaryPath(nil) != "omp" || OmpModel(nil) != "" || OmpThinking(nil) != "" {
		t.Fatal("nil omp defaults incorrect")
	}
	cfg := &OmpConfig{Path: "/definitely/missing/omp-binary"}
	if _, err := ResolveOmpBinary(cfg); err == nil {
		t.Fatal("missing omp binary resolved")
	}
	dir := t.TempDir()
	bin := filepath.Join(dir, "omp")
	if err := os.WriteFile(bin, []byte("#!/bin/sh\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	got, err := ResolveOmpBinary(&OmpConfig{Path: bin})
	if err != nil || got != bin {
		t.Fatalf("ResolveOmpBinary = %q err=%v", got, err)
	}
}
