package config

import (
	"strings"
	"testing"
)

func TestApplyBuiltinModelOverride(t *testing.T) {
	agents := ResolveAgents(nil, nil)
	good, ok := FindAgent(agents, "good")
	if !ok {
		t.Fatal("missing good agent")
	}
	ompDef, ok := FindAgent(agents, "omp-good")
	if !ok {
		t.Fatal("missing omp-good agent")
	}
	unknownModel := good
	unknownModel.ModelAlias = ""
	unsupportedEffort := good
	unsupportedEffort.Effort = "xhigh"
	customThreshold := good
	customThreshold.ContextThresholdPercent = 77

	cases := []struct {
		name      string
		def       AgentDef
		model     string
		effort    string
		wantAlias string
		wantName  string
		wantProv  string
		wantID    string
		wantEff   string
		wantErr   string
	}{
		{"empty leaves def", good, "", "", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "opencode-go", "deepseek-v4.1-flash", "high", ""},
		{"whitespace leaves def", good, " ", " ", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "opencode-go", "deepseek-v4.1-flash", "high", ""},
		{"model keeps valid effort", good, "k3.1-pro", "", "k3.1-pro", "Kimi K3.1 Pro", "kimi-code", "k3.1-pro", "high", ""},
		{"model and effort", good, "k3.2-flash", "max", "k3.2-flash", "Kimi K3.2 Flash", "kimi-code", "k3.2-flash", "max", ""},
		{"model trims spaces", good, "  k3.1-pro  ", " low ", "k3.1-pro", "Kimi K3.1 Pro", "kimi-code", "k3.1-pro", "low", ""},
		{"model with unsupported def effort falls back", unsupportedEffort, "k3.1-pro", "", "k3.1-pro", "Kimi K3.1 Pro", "kimi-code", "k3.1-pro", "high", ""},
		{"effort only", good, "", "low", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "opencode-go", "deepseek-v4.1-flash", "low", ""},
		{"effort only unknown alias uses provider lookup", unknownModel, "", "max", "", "DeepSeek V4.1 Flash", "opencode-go", "deepseek-v4.1-flash", "max", ""},
		{"invalid alias", good, "gpt-5", "", "", "", "", "", "", "deepseek-v4.1-flash, k3.1-pro, k3.2-flash"},
		{"invalid effort with model", good, "k3.1-pro", "medium", "", "", "", "", "", "low, high, max"},
		{"invalid effort only", good, "", "xhigh", "", "", "", "", "", "low, high, max"},
		{"control char model", good, "k3.1-pro\n", "", "", "", "", "", "", "model"},
		{"control char effort", good, "", "high\t", "", "", "", "", "", "effort"},
		{"model too long", good, strings.Repeat("m", 1025), "", "", "", "", "", "", "model must be at most 1024"},
		{"omp model rejected", ompDef, "k3.1-pro", "", "", "", "", "", "", "builtin"},
		{"omp effort rejected", ompDef, "", "low", "", "", "", "", "", "builtin"},
		{"omp empty leaves def", ompDef, "", "", ompDef.ModelAlias, ompDef.ModelName, ompDef.Provider, ompDef.ModelID, ompDef.Effort, ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, err := ApplyBuiltinModelOverride(tc.def, tc.model, tc.effort)
			if tc.wantErr != "" {
				if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
					t.Fatalf("err = %v, want substring %q", err, tc.wantErr)
				}
				if got != tc.def {
					t.Fatalf("error result mutated def: %+v", got)
				}
				return
			}
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			if got.ModelAlias != tc.wantAlias || got.ModelName != tc.wantName || got.Provider != tc.wantProv || got.ModelID != tc.wantID || got.Effort != tc.wantEff {
				t.Fatalf("override = alias=%q name=%q provider=%q id=%q effort=%q; want alias=%q name=%q provider=%q id=%q effort=%q",
					got.ModelAlias, got.ModelName, got.Provider, got.ModelID, got.Effort,
					tc.wantAlias, tc.wantName, tc.wantProv, tc.wantID, tc.wantEff)
			}
			if got.ID != tc.def.ID || got.Name != tc.def.Name || got.Tier != tc.def.Tier || got.Executor != tc.def.Executor ||
				got.Prompt != tc.def.Prompt || got.Revision != tc.def.Revision || got.IntendedUse != tc.def.IntendedUse ||
				got.ContextThresholdPercent != tc.def.ContextThresholdPercent {
				t.Fatalf("override changed unrelated fields: %+v", got)
			}
		})
	}

	if got, err := ApplyBuiltinModelOverride(customThreshold, "k3.1-pro", "max"); err != nil || got.ContextThresholdPercent != 77 {
		t.Fatalf("model override changed contextThresholdPercent: %+v err=%v", got, err)
	}
	if got, err := ApplyBuiltinModelOverride(customThreshold, "", "low"); err != nil || got.ContextThresholdPercent != 77 {
		t.Fatalf("effort override changed contextThresholdPercent: %+v err=%v", got, err)
	}
}
