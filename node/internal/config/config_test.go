package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestDefaultsAndDerivedOrigin(t *testing.T) {
	if DefaultDeviceListen != "0.0.0.0:7443" {
		t.Fatalf("unexpected device default: %q", DefaultDeviceListen)
	}
	limits := DefaultLimits()
	if limits.MaxActiveWorkers != 16 || limits.MaxReadBytes != 262144 || limits.PairingCodeTTLSeconds != 300 {
		t.Fatalf("limits defaults wrong: %+v", limits)
	}
	if err := ValidateLimits(limits); err != nil {
		t.Fatalf("default limits invalid: %v", err)
	}
	bad := limits
	bad.MaxReadFileBytes = bad.MaxReadBytes - 1
	if err := ValidateLimits(bad); err == nil {
		t.Fatal("invalid read file cap accepted")
	}

	t.Setenv("XDG_DATA_HOME", "/tmp/example-xdg")
	if got := DefaultDataDir(); got != filepath.Join("/tmp/example-xdg", "collab") {
		t.Fatalf("DefaultDataDir = %q", got)
	}

	for _, listen := range []string{"127.0.0.1:7443", "0.0.0.0:7443"} {
		got, err := DerivePublicOrigin(listen)
		if err != nil || !strings.HasPrefix(got, "http://") || !strings.HasSuffix(got, ":7443") ||
			strings.Contains(got, "127.0.0.1") || strings.Contains(got, "0.0.0.0") {
			t.Fatalf("derived origin for %q = %q, %v", listen, got, err)
		}
	}
	if got, err := DerivePublicOrigin("192.168.1.20:7443"); err != nil || got != "http://192.168.1.20:7443" {
		t.Fatalf("explicit LAN origin = %q, %v", got, err)
	}

	for _, good := range []string{"http://collab.example:7443", "http://COLLAB.example:7443/", "http://192.168.1.20:7443"} {
		if _, err := NormalizePublicOrigin(good); err != nil {
			t.Fatalf("origin %q rejected: %v", good, err)
		}
	}
	for _, bad := range []string{
		"https://192.168.1.20:7443", "http://127.0.0.1:7443", "http://localhost:7443",
		"http://0.0.0.0:7443", "http://[::]:7443", "http://x:1/path", "http://u:p@192.168.1.20:1",
		"http://192.168.1.20:1?q=1",
	} {
		if _, err := NormalizePublicOrigin(bad); err == nil {
			t.Fatalf("origin %q accepted", bad)
		}
	}
	if got, err := NormalizePublicOrigin("http://COLLAB.example:7443/"); err != nil || got != "http://collab.example:7443" {
		t.Fatalf("origin normalized = %q, %v", got, err)
	}
}

func TestValidateDeviceListen(t *testing.T) {
	for _, good := range []string{"0.0.0.0:7443", "127.0.0.1:7443", "[::]:7443", "localhost:7443"} {
		if err := ValidateDeviceListen(good); err != nil {
			t.Fatalf("device listen %q rejected: %v", good, err)
		}
	}
	for _, bad := range []string{"0.0.0.0", "0.0.0.0:0", "bad host!:7443"} {
		if err := ValidateDeviceListen(bad); err == nil {
			t.Fatalf("bad device listen %q accepted", bad)
		}
	}
}

func TestValidateProject(t *testing.T) {
	dir := t.TempDir()
	realRoot := filepath.Join(dir, "project")
	if err := os.MkdirAll(realRoot, 0o755); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(dir, "link")
	if err := os.Symlink(realRoot, link); err != nil {
		t.Fatal(err)
	}
	limits := DefaultLimits()
	p := ProjectConfig{ID: "demo", Name: "Demo", Root: link}
	if err := ValidateProject(&p, limits); err != nil {
		t.Fatalf("valid project rejected: %v", err)
	}
	if p.Root != realRoot || p.MaxWorkers != DefaultMaxWorkers {
		t.Fatalf("project normalized = %+v", p)
	}
	if err := ValidateProject(&ProjectConfig{ID: "demo", Name: "Demo", Root: "relative/path"}, limits); err == nil {
		t.Fatal("relative root accepted")
	}
	if err := ValidateProject(&ProjectConfig{ID: "demo", Name: "Demo", Root: filepath.Join(dir, "missing")}, limits); err == nil {
		t.Fatal("missing root accepted")
	}
	if err := ValidateProject(&ProjectConfig{ID: "bad id", Name: "Demo", Root: realRoot}, limits); err == nil {
		t.Fatal("invalid id accepted")
	}
	if err := ValidateProject(&ProjectConfig{ID: "demo", Name: "Demo", Root: realRoot, MaxWorkers: limits.MaxActiveWorkers + 1}, limits); err == nil {
		t.Fatal("maxWorkers above active limit accepted")
	}
}

func TestValidateModel(t *testing.T) {
	m := ModelConfig{
		Alias: "m1", Name: "Model One", Provider: "acme", ModelID: "m1-pro",
		Efforts: []string{"low", "high"}, DefaultEffort: "low",
	}
	if err := ValidateModel(&m); err != nil {
		t.Fatalf("valid model rejected: %v", err)
	}
	for _, mutate := range []func(*ModelConfig){
		func(m *ModelConfig) { m.Efforts = []string{"turbo"} },
		func(m *ModelConfig) { m.Efforts = []string{"low", "low"} },
		func(m *ModelConfig) { m.DefaultEffort = "high" },
		func(m *ModelConfig) { m.Alias = "bad alias" },
		func(m *ModelConfig) { m.ModelID = "-bad" },
	} {
		m := ModelConfig{
			Alias: "m1", Name: "Model One", Provider: "acme", ModelID: "m1-pro",
			Efforts: []string{"low"}, DefaultEffort: "low",
		}
		mutate(&m)
		if err := ValidateModel(&m); err == nil {
			t.Fatalf("invalid model accepted: %+v", m)
		}
	}
}

func TestCharacterLimitsCountUTF8Runes(t *testing.T) {
	cjk := func(n int) string { return strings.Repeat("界", n) }
	limits := DefaultLimits()

	settings := Settings{Name: cjk(100), PublicOrigin: "http://192.168.1.20:7443", Limits: limits}
	if err := ValidateSettings(&settings); err != nil {
		t.Fatalf("100-rune CJK nodeName rejected: %v", err)
	}
	settings.Name = cjk(101)
	if err := ValidateSettings(&settings); err == nil {
		t.Fatal("101-rune CJK nodeName accepted")
	}

	root := t.TempDir()
	project := ProjectConfig{ID: "cjk", Name: cjk(100), Root: root}
	if err := ValidateProject(&project, limits); err != nil {
		t.Fatalf("100-rune CJK project name rejected: %v", err)
	}
	project = ProjectConfig{ID: "cjk2", Name: cjk(101), Root: root}
	if err := ValidateProject(&project, limits); err == nil {
		t.Fatal("101-rune CJK project name accepted")
	}

	model := ModelConfig{
		Alias: "cjk", Name: cjk(100), Provider: "acme", ModelID: cjk(200),
		Efforts: []string{"low"}, DefaultEffort: "low",
	}
	if err := ValidateModel(&model); err != nil {
		t.Fatalf("100-rune CJK model name / 200-rune CJK modelId rejected: %v", err)
	}
	model = ModelConfig{
		Alias: "cjk2", Name: cjk(101), Provider: "acme", ModelID: "ok",
		Efforts: []string{"low"}, DefaultEffort: "low",
	}
	if err := ValidateModel(&model); err == nil {
		t.Fatal("101-rune CJK model name accepted")
	}
	model = ModelConfig{
		Alias: "cjk3", Name: "ok", Provider: "acme", ModelID: cjk(201),
		Efforts: []string{"low"}, DefaultEffort: "low",
	}
	if err := ValidateModel(&model); err == nil {
		t.Fatal("201-rune CJK modelId accepted")
	}
}

func TestValidateSettings(t *testing.T) {
	s := Settings{
		Name: "node", PublicOrigin: "http://192.168.1.20:7443/", Limits: DefaultLimits(),
	}
	if err := ValidateSettings(&s); err != nil {
		t.Fatalf("valid settings rejected: %v", err)
	}
	if s.PublicOrigin != "http://192.168.1.20:7443" {
		t.Fatalf("origin not normalized: %q", s.PublicOrigin)
	}
	for _, mutate := range []func(*Settings){
		func(s *Settings) { s.Name = " " },
		func(s *Settings) { s.PublicOrigin = "https://192.168.1.20:7443" },
		func(s *Settings) { s.PublicOrigin = "http://127.0.0.1:7443" },
		func(s *Settings) { s.Limits.MaxActiveWorkers = 0 },
		func(s *Settings) { s.Limits.ToolTimeoutSeconds = 0 },
	} {
		cand := s
		mutate(&cand)
		if err := ValidateSettings(&cand); err == nil {
			t.Fatalf("invalid settings accepted: %+v", cand)
		}
	}
}
