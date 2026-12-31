package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAgentsConfigValidationAndTrimming(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))

	cfg := baseConfig(dataDir, project)
	cfg.Agents = &AgentsConfig{}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("empty agents block rejected: %v", err)
	}
	cfg = baseConfig(dataDir, project)
	cfg.Agents = &AgentsConfig{
		Builtin: &BuiltinAgentsConfig{
			Small: BuiltinTierConfig{Model: "  k3.2-flash ", Effort: " max "},
			Good:  BuiltinTierConfig{Model: " k3.1-pro", Effort: "low"},
			Slow:  BuiltinTierConfig{Effort: "high"},
		},
		Omp: &OmpAgentsConfig{
			Small: OmpTierConfig{Model: "  custom-model  ", Thinking: " high "},
			Good:  OmpTierConfig{Thinking: "low"},
			Slow:  OmpTierConfig{Model: "explicit-model"},
		},
	}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		t.Fatalf("valid agents block rejected: %v", err)
	}
	if cfg.Agents.Builtin.Small.Model != "k3.2-flash" || cfg.Agents.Builtin.Small.Effort != "max" ||
		cfg.Agents.Builtin.Good.Model != "k3.1-pro" || cfg.Agents.Builtin.Slow.Effort != "high" {
		t.Fatalf("builtin values not trimmed: %+v", cfg.Agents.Builtin)
	}
	if cfg.Agents.Omp.Small.Model != "custom-model" || cfg.Agents.Omp.Small.Thinking != "high" ||
		cfg.Agents.Omp.Slow.Model != "explicit-model" {
		t.Fatalf("omp values not trimmed: %+v", cfg.Agents.Omp)
	}

	badCases := []struct {
		name   string
		agents *AgentsConfig
		want   string
	}{
		{"bad builtin alias", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Small: BuiltinTierConfig{Model: "k3.9"}}}, "agents.builtin.small.model"},
		{"bad slow alias", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Slow: BuiltinTierConfig{Model: "deepseek-v4.1"}}}, "agents.builtin.slow.model"},
		{"bad effort", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{Effort: "medium"}}}, "agents.builtin.good.effort"},
		{"bad effort for model", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Small: BuiltinTierConfig{Model: "k3.2-flash", Effort: "xhigh"}}}, "agents.builtin.small.effort"},
		{"model control char", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Small: BuiltinTierConfig{Model: "k3.1-pro\n"}}}, "agents.builtin.small.model"},
		{"effort control char", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{Effort: "high\t"}}}, "agents.builtin.good.effort"},
		{"model too long", &AgentsConfig{Builtin: &BuiltinAgentsConfig{Slow: BuiltinTierConfig{Model: strings.Repeat("m", 1025)}}}, "agents.builtin.slow.model"},
		{"omp model control char", &AgentsConfig{Omp: &OmpAgentsConfig{Small: OmpTierConfig{Model: "bad\x00model"}}}, "agents.omp.small.model"},
		{"omp model too long", &AgentsConfig{Omp: &OmpAgentsConfig{Good: OmpTierConfig{Model: strings.Repeat("m", 1025)}}}, "agents.omp.good.model"},
		{"bad omp thinking", &AgentsConfig{Omp: &OmpAgentsConfig{Slow: OmpTierConfig{Thinking: "extreme"}}}, "agents.omp.slow.thinking"},
		{"omp thinking control char", &AgentsConfig{Omp: &OmpAgentsConfig{Small: OmpTierConfig{Thinking: "high\t"}}}, "agents.omp.small.thinking"},
	}
	for _, tc := range badCases {
		t.Run(tc.name, func(t *testing.T) {
			cfg := baseConfig(dataDir, project)
			cfg.Agents = tc.agents
			err := ValidateNodeConfig(cfg, dataDir)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("error = %v, want substring %q", err, tc.want)
			}
		})
	}
}

func TestAgentsConfigRejectsUnknownKeysAtEveryLevel(t *testing.T) {
	base := mkdir(t, t.TempDir())
	dataDir := mkdir(t, filepath.Join(base, "data"))
	project := mkdir(t, filepath.Join(base, "project"))
	prefix := `{"version":1,"nodeId":"node-1","nodeName":"test node","listen":"127.0.0.1:7443","projects":[{"id":"p0","root":"` + project + `"}],"providerKeys":{},"agents":`
	cases := []struct {
		name string
		json string
	}{
		{"agents unknown field", `{"unknown":true}`},
		{"builtin unknown field", `{"builtin":{"unknown":true}}`},
		{"builtin tier unknown field", `{"builtin":{"small":{"model":"k3.1-pro","unknown":true}}}`},
		{"builtin tier wrong family key", `{"builtin":{"good":{"thinking":"high"}}}`},
		{"omp unknown field", `{"omp":{"unknown":true}}`},
		{"omp tier unknown field", `{"omp":{"slow":{"thinking":"max","unknown":true}}}`},
		{"omp tier wrong family key", `{"omp":{"small":{"effort":"low"}}}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body := prefix + tc.json + "}"
			if err := os.WriteFile(filepath.Join(dataDir, "config.json"), []byte(body), 0o600); err != nil {
				t.Fatal(err)
			}
			if _, err := LoadNodeConfig(dataDir); err == nil || !strings.Contains(err.Error(), "unknown") {
				t.Fatalf("unknown key error = %v", err)
			}
		})
	}
}

func TestResolveAgentsPartialConfigAndOmpFallback(t *testing.T) {
	byID := func(agents []AgentDef) map[string]AgentDef {
		out := map[string]AgentDef{}
		for _, a := range agents {
			out[a.ID] = a
		}
		return out
	}

	// Absent families/tiers use per-tier defaults.
	defs := byID(ResolveAgents(&AgentsConfig{
		Builtin: &BuiltinAgentsConfig{Good: BuiltinTierConfig{Model: "k3.2-flash"}},
	}, nil))
	if defs["small"].ModelAlias != "deepseek-v4.1-flash" || defs["small"].Effort != "low" {
		t.Fatalf("small default = %+v", defs["small"])
	}
	if defs["good"].ModelAlias != "k3.2-flash" || defs["good"].Effort != "high" || defs["good"].Provider != "kimi-code" {
		t.Fatalf("good override = %+v", defs["good"])
	}
	if defs["slow"].ModelAlias != "k3.1-pro" || defs["slow"].Effort != "max" {
		t.Fatalf("slow default = %+v", defs["slow"])
	}

	// Explicit omp tier values win over the legacy global fallback.
	legacy := &OmpConfig{Model: "legacy-model", Thinking: "low"}
	defs = byID(ResolveAgents(&AgentsConfig{
		Builtin: &BuiltinAgentsConfig{
			Small: BuiltinTierConfig{Effort: "high"},
			Slow:  BuiltinTierConfig{Model: "k3.2-flash", Effort: "low"},
		},
		Omp: &OmpAgentsConfig{
			Small: OmpTierConfig{Model: "tier-model", Thinking: "high"},
			Good:  OmpTierConfig{},
			Slow:  OmpTierConfig{Thinking: "max"},
		},
	}, legacy))
	if defs["small"].ModelAlias != "deepseek-v4.1-flash" || defs["small"].Effort != "high" {
		t.Fatalf("builtin small override = %+v", defs["small"])
	}
	if defs["slow"].ModelAlias != "k3.2-flash" || defs["slow"].Effort != "low" || defs["slow"].Provider != "kimi-code" {
		t.Fatalf("builtin slow override = %+v", defs["slow"])
	}
	if defs["omp-small"].ModelID != "tier-model" || defs["omp-small"].ModelName != "tier-model" || defs["omp-small"].Effort != "high" {
		t.Fatalf("omp small override = %+v", defs["omp-small"])
	}
	if defs["omp-good"].ModelID != "legacy-model" || defs["omp-good"].ModelName != "legacy-model" || defs["omp-good"].Effort != "low" {
		t.Fatalf("omp good legacy fallback = %+v", defs["omp-good"])
	}
	if defs["omp-slow"].ModelID != "legacy-model" || defs["omp-slow"].ModelName != "legacy-model" || defs["omp-slow"].Effort != "max" {
		t.Fatalf("omp slow override/fallback = %+v", defs["omp-slow"])
	}

	// No explicit model/thinking and no legacy global values leave role defaults.
	defs = byID(ResolveAgents(nil, &OmpConfig{}))
	for _, id := range []string{"omp-small", "omp-good", "omp-slow"} {
		a := defs[id]
		if a.ModelID != "" || a.ModelName != "omp default" || a.Effort != "" {
			t.Fatalf("%s defaults = %+v", id, a)
		}
	}
}

func TestAgentsBootstrapOmitsBlockAndExistingConfigStaysValid(t *testing.T) {
	home := mkdir(t, filepath.Join(t.TempDir(), "home"))
	t.Setenv("HOME", home)
	freshDir := mkdir(t, filepath.Join(home, ".local", "share", "collab"))
	cfg, fresh, err := LoadOrBootstrap(freshDir)
	if err != nil || !fresh || cfg.Agents != nil {
		t.Fatalf("fresh bootstrap agents = %+v fresh=%v err=%v", cfg.Agents, fresh, err)
	}
	raw, err := os.ReadFile(filepath.Join(freshDir, "config.json"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), `"agents"`) {
		t.Fatalf("fresh config.json should omit agents block: %s", raw)
	}
}

func TestAgentsHelpersForProfiles(t *testing.T) {
	for id, wantRole := range map[string]string{
		"small": "smol", "omp-small": "smol",
		"good": "task", "omp-good": "task",
		"slow": "slow", "omp-slow": "slow",
		"omp": "", "task": "", "designer": "", "missing": "",
	} {
		if got := OmpRoleForProfileID(id); got != wantRole {
			t.Fatalf("OmpRoleForProfileID(%q) = %q, want %q", id, got, wantRole)
		}
	}
	if PromptForProfileID("omp-small") != smallPrompt || PromptForProfileID("good") != goodPrompt ||
		PromptForProfileID("omp-slow") != slowPrompt || PromptForProfileID("omp") != goodPrompt {
		t.Fatal("PromptForProfileID tier mapping mismatch")
	}
}
