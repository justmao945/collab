package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func intPtr(v int) *int { return &v }

func TestBuiltinContextThresholdPercentDefaultsAndOverrides(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))

	// Unset tiers default to 50.
	cfg := baseConfig(dataDir, project)
	cfg.Agents = &AgentsConfig{Builtin: &BuiltinAgentsConfig{
		Small: BuiltinTierConfig{Model: "k3.2-flash"},
	}}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("default threshold config rejected: %v", err)
	}
	defs := ResolveAgents(cfg.Agents, nil)
	byID := map[string]AgentDef{}
	for _, a := range defs {
		byID[a.ID] = a
	}
	if byID["small"].ContextThresholdPercent != DefaultContextCompactionPercent ||
		byID["good"].ContextThresholdPercent != DefaultContextCompactionPercent ||
		byID["slow"].ContextThresholdPercent != DefaultContextCompactionPercent {
		t.Fatalf("default thresholds = small:%d good:%d slow:%d",
			byID["small"].ContextThresholdPercent, byID["good"].ContextThresholdPercent, byID["slow"].ContextThresholdPercent)
	}
	if ContextThresholdPercentFor(nil, "small") != DefaultContextCompactionPercent ||
		ContextThresholdPercentFor(cfg.Agents, "good") != DefaultContextCompactionPercent {
		t.Fatal("ContextThresholdPercentFor default mismatch")
	}

	// Explicit values including boundaries are accepted and resolved.
	cfg = baseConfig(dataDir, project)
	cfg.Agents = &AgentsConfig{Builtin: &BuiltinAgentsConfig{
		Small: BuiltinTierConfig{ContextThresholdPercent: intPtr(10)},
		Good:  BuiltinTierConfig{ContextThresholdPercent: intPtr(30)},
		Slow:  BuiltinTierConfig{ContextThresholdPercent: intPtr(95)},
	}}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("valid thresholds rejected: %v", err)
	}
	if got := ContextThresholdPercentFor(cfg.Agents, "small"); got != 10 {
		t.Fatalf("small threshold = %d, want 10", got)
	}
	if got := ContextThresholdPercentFor(cfg.Agents, "good"); got != 30 {
		t.Fatalf("good threshold = %d, want 30", got)
	}
	if got := ContextThresholdPercentFor(cfg.Agents, "slow"); got != 95 {
		t.Fatalf("slow threshold = %d, want 95", got)
	}
	byID = map[string]AgentDef{}
	for _, a := range ResolveAgents(cfg.Agents, nil) {
		byID[a.ID] = a
	}
	if byID["good"].ContextThresholdPercent != 30 || byID["omp-good"].ContextThresholdPercent != 0 {
		t.Fatalf("resolved thresholds = %+v %+v", byID["good"], byID["omp-good"])
	}

	// 80 also validates.
	cfg = baseConfig(dataDir, project)
	cfg.Agents = &AgentsConfig{Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{ContextThresholdPercent: intPtr(80)}}}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("80 threshold rejected: %v", err)
	}
	if got := ContextThresholdPercentFor(cfg.Agents, "good"); got != 80 {
		t.Fatalf("good threshold = %d, want 80", got)
	}
}

func TestBuiltinContextThresholdPercentRejectsOutOfRange(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	cases := []struct {
		tier  string
		value int
	}{
		{"small", 0},
		{"small", 5},
		{"good", 99},
		{"slow", -1},
		{"good", 96},
	}
	for _, tc := range cases {
		cfg := baseConfig(dataDir, project)
		b := &BuiltinAgentsConfig{}
		switch tc.tier {
		case "small":
			b.Small.ContextThresholdPercent = intPtr(tc.value)
		case "good":
			b.Good.ContextThresholdPercent = intPtr(tc.value)
		case "slow":
			b.Slow.ContextThresholdPercent = intPtr(tc.value)
		}
		cfg.Agents = &AgentsConfig{Builtin: b}
		want := "agents.builtin." + tc.tier + ".contextThresholdPercent"
		if err := ValidateNodeConfig(cfg, dataDir); err == nil || !strings.Contains(err.Error(), want) {
			t.Fatalf("value %d error = %v, want substring %q", tc.value, err, want)
		}
	}
}

func TestContextThresholdJSONStrictnessAndCopy(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	prefix := `{"version":1,"nodeId":"node-1","nodeName":"test node","listen":"127.0.0.1:7443","projects":[{"id":"p0","root":"` + project + `"}],"providerKeys":{},"agents":`
	writeCfg := func(body string) error {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dataDir, "config.json"), []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
		_, err := LoadNodeConfig(dataDir)
		return err
	}

	// A non-integer value is rejected during strict decode with the field path.
	err := writeCfg(prefix + `{"builtin":{"small":{"contextThresholdPercent":30.5}}}}`)
	if err == nil || !strings.Contains(err.Error(), "agents.builtin.small.contextThresholdPercent") {
		t.Fatalf("non-integer error = %v, want field path", err)
	}

	// omp tiers do not support this field.
	err = writeCfg(prefix + `{"omp":{"good":{"contextThresholdPercent":30}}}}`)
	if err == nil || !strings.Contains(err.Error(), "unknown") {
		t.Fatalf("omp threshold error = %v, want unknown field", err)
	}

	// Valid values load strictly.
	if err := writeCfg(prefix + `{"builtin":{"good":{"contextThresholdPercent":30}}}}`); err != nil {
		t.Fatalf("valid threshold config rejected: %v", err)
	}

	// CopyAgentsConfig deep-copies the pointer.
	orig := &AgentsConfig{Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{ContextThresholdPercent: intPtr(30)}}}
	copied := CopyAgentsConfig(orig)
	*copied.Builtin.Good.ContextThresholdPercent = 70
	if *orig.Builtin.Good.ContextThresholdPercent != 30 {
		t.Fatalf("copy shared pointer: original changed to %d", *orig.Builtin.Good.ContextThresholdPercent)
	}
}
