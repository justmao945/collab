package config

import (
	"fmt"
	"strings"

	"collab/node/internal/provider"
)

// BuiltinTierConfig is one optional native tier override. Empty values use the
// tier's default model and effort. ContextThresholdPercent is a pointer so an
// omitted value uses DefaultContextCompactionPercent while an explicit 0 is
// rejected by validation.
type BuiltinTierConfig struct {
	Model                   string   `json:"model,omitempty"`
	Effort                  string   `json:"effort,omitempty"`
	MCP                     []string `json:"mcp,omitempty"`
	ContextThresholdPercent *int     `json:"contextThresholdPercent,omitempty"`
}

// OmpTierConfig is one optional omp tier override. Empty values fall back to
// the legacy global omp.model/omp.thinking, then to the omp role default/none.
type OmpTierConfig struct {
	Model    string `json:"model,omitempty"`
	Thinking string `json:"thinking,omitempty"`
}

// BuiltinAgentsConfig is the optional strict "agents.builtin" family.
type BuiltinAgentsConfig struct {
	Small BuiltinTierConfig `json:"small"`
	Good  BuiltinTierConfig `json:"good"`
	Slow  BuiltinTierConfig `json:"slow"`
}

// OmpAgentsConfig is the optional strict "agents.omp" family.
type OmpAgentsConfig struct {
	Small OmpTierConfig `json:"small"`
	Good  OmpTierConfig `json:"good"`
	Slow  OmpTierConfig `json:"slow"`
}

// AgentsConfig is the optional desktop-authored "agents" block. Presence or
// absence of any family or tier leaves those tiers on their defaults.
type AgentsConfig struct {
	Builtin *BuiltinAgentsConfig `json:"builtin,omitempty"`
	Omp     *OmpAgentsConfig     `json:"omp,omitempty"`
}

func validateAgentField(path, raw string) (string, error) {
	if len(raw) > 1024 {
		return "", fmt.Errorf("%s must be at most 1024 bytes", path)
	}
	if hasControlChars(raw) {
		return "", fmt.Errorf("%s contains invalid characters", path)
	}
	return strings.TrimSpace(raw), nil
}

func findTierSpec(tier string) (tierSpec, bool) {
	for _, spec := range tierSpecs {
		if spec.Tier == tier {
			return spec, true
		}
	}
	return tierSpec{}, false
}

func validateBuiltinTier(path string, tier *BuiltinTierConfig, spec tierSpec, mcpDefined map[string]bool) error {
	model, err := validateAgentField(path+".model", tier.Model)
	if err != nil {
		return err
	}
	effort, err := validateAgentField(path+".effort", tier.Effort)
	if err != nil {
		return err
	}
	tier.Model, tier.Effort = model, effort
	alias := model
	if alias == "" {
		alias = spec.DefaultModel
	}
	def, ok := LookupModel(alias)
	if !ok {
		return fmt.Errorf("%s.model must be one of %s", path, strings.Join(catalogAliases(), ", "))
	}
	effectiveEffort := effort
	if effectiveEffort == "" {
		effectiveEffort = spec.DefaultEffort
	}
	if !containsString(def.Efforts, effectiveEffort) {
		return fmt.Errorf("%s.effort must be one of %s for model %q", path, strings.Join(def.Efforts, ", "), def.Alias)
	}
	if p := tier.ContextThresholdPercent; p != nil && (*p < 10 || *p > 95) {
		return fmt.Errorf("%s.contextThresholdPercent must be between 10 and 95", path)
	}
	if err := ValidateMCPTierAllowlist(path+".mcp", tier.MCP, mcpDefined); err != nil {
		return err
	}
	if len(tier.MCP) == 0 {
		tier.MCP = nil
	}
	return nil
}

func validateOmpTier(path string, tier *OmpTierConfig) error {
	model, err := validateAgentField(path+".model", tier.Model)
	if err != nil {
		return err
	}
	thinking, err := validateAgentField(path+".thinking", tier.Thinking)
	if err != nil {
		return err
	}
	tier.Model, tier.Thinking = model, thinking
	if !ompThinkingLevels[thinking] {
		return fmt.Errorf("%s.thinking must be one of off, minimal, low, medium, high, xhigh, max, persistent, auto, or empty", path)
	}
	return nil
}

func validateAgentsConfig(c *AgentsConfig, mcpCfg *MCPConfig) error {
	if c == nil {
		return nil
	}
	mcpDefined := MCPDefinedIDs(mcpCfg)
	if c.Builtin != nil {
		tiers := []struct {
			name string
			cfg  *BuiltinTierConfig
		}{
			{"small", &c.Builtin.Small},
			{"good", &c.Builtin.Good},
			{"slow", &c.Builtin.Slow},
		}
		for _, tier := range tiers {
			spec, _ := findTierSpec(tier.name)
			if err := validateBuiltinTier("agents.builtin."+tier.name, tier.cfg, spec, mcpDefined); err != nil {
				return err
			}
		}
	}
	if c.Omp != nil {
		tiers := []struct {
			name string
			cfg  *OmpTierConfig
		}{
			{"small", &c.Omp.Small},
			{"good", &c.Omp.Good},
			{"slow", &c.Omp.Slow},
		}
		for _, tier := range tiers {
			if err := validateOmpTier("agents.omp."+tier.name, tier.cfg); err != nil {
				return err
			}
		}
	}
	return nil
}

// CopyAgentsConfig returns a deep copy of an optional AgentsConfig.
func CopyAgentsConfig(c *AgentsConfig) *AgentsConfig {
	if c == nil {
		return nil
	}
	out := *c
	if c.Builtin != nil {
		b := *c.Builtin
		b.Small = copyBuiltinTierConfig(c.Builtin.Small)
		b.Good = copyBuiltinTierConfig(c.Builtin.Good)
		b.Slow = copyBuiltinTierConfig(c.Builtin.Slow)
		out.Builtin = &b
	}
	if c.Omp != nil {
		o := *c.Omp
		out.Omp = &o
	}
	return &out
}

func copyBuiltinTierConfig(tier BuiltinTierConfig) BuiltinTierConfig {
	out := tier
	out.MCP = append([]string(nil), tier.MCP...)
	if tier.ContextThresholdPercent != nil {
		v := *tier.ContextThresholdPercent
		out.ContextThresholdPercent = &v
	}
	return out
}

func builtinContextThresholdPercent(tier BuiltinTierConfig) int {
	if tier.ContextThresholdPercent == nil {
		return DefaultContextCompactionPercent
	}
	return *tier.ContextThresholdPercent
}

// ContextThresholdPercentFor returns the configured compaction threshold for
// one builtin tier, falling back to DefaultContextCompactionPercent.
func ContextThresholdPercentFor(cfg *AgentsConfig, tier string) int {
	switch tier {
	case "small", "good", "slow":
		return builtinContextThresholdPercent(builtinTierConfig(cfg, tier))
	}
	return DefaultContextCompactionPercent
}

func builtinTierConfig(c *AgentsConfig, tier string) BuiltinTierConfig {
	if c == nil || c.Builtin == nil {
		return BuiltinTierConfig{}
	}
	switch tier {
	case "small":
		return c.Builtin.Small
	case "good":
		return c.Builtin.Good
	case "slow":
		return c.Builtin.Slow
	}
	return BuiltinTierConfig{}
}

func ompTierConfig(c *AgentsConfig, tier string) OmpTierConfig {
	if c == nil || c.Omp == nil {
		return OmpTierConfig{}
	}
	switch tier {
	case "small":
		return c.Omp.Small
	case "good":
		return c.Omp.Good
	case "slow":
		return c.Omp.Slow
	}
	return OmpTierConfig{}
}

func resolveBuiltinAgent(spec tierSpec, tier BuiltinTierConfig) AgentDef {
	alias := tier.Model
	if alias == "" {
		alias = spec.DefaultModel
	}
	model, ok := LookupModel(alias)
	if !ok {
		alias = spec.DefaultModel
		model, _ = LookupModel(alias)
	}
	effort := tier.Effort
	if effort == "" || !containsString(model.Efforts, effort) {
		effort = spec.DefaultEffort
	}
	return AgentDef{
		ID: spec.Tier, Name: spec.BuiltinName, Tier: spec.Tier, Executor: executorBuiltin,
		Provider: model.Provider, ModelAlias: model.Alias, ModelName: model.Name, ModelID: model.ModelID,
		Effort: effort, Role: "", Revision: AgentRevision,
		ContextThresholdPercent: builtinContextThresholdPercent(tier),
		IntendedUse:             spec.Description, Prompt: spec.Prompt,
	}
}

func resolveOmpAgent(spec tierSpec, tier OmpTierConfig, omp *OmpConfig) AgentDef {
	model := tier.Model
	if model == "" {
		model = OmpModel(omp)
	}
	thinking := tier.Thinking
	if thinking == "" {
		thinking = OmpThinking(omp)
	}
	name := model
	if name == "" {
		name = "omp default"
	}
	return AgentDef{
		ID: "omp-" + spec.Tier, Name: spec.OmpName, Tier: spec.Tier, Executor: executorOmp,
		Provider: "omp", ModelAlias: "omp", ModelName: name, ModelID: model,
		Effort: thinking, Role: spec.Role, Revision: AgentRevision,
		IntendedUse: spec.Description + ompDescriptionSuffix, Prompt: spec.Prompt,
	}
}

// ResolveAgents resolves the ordered built-in Agent catalog for the given
// optional agents block and legacy omp fallbacks. Order is small(builtin),
// small(omp), good(builtin), good(omp), slow(builtin), slow(omp).
func ResolveAgents(cfg *AgentsConfig, omp *OmpConfig) []AgentDef {
	out := make([]AgentDef, 0, len(tierSpecs)*2)
	for _, spec := range tierSpecs {
		out = append(out, resolveBuiltinAgent(spec, builtinTierConfig(cfg, spec.Tier)))
		out = append(out, resolveOmpAgent(spec, ompTierConfig(cfg, spec.Tier), omp))
	}
	return out
}

// FindAgent resolves one built-in Agent by exact ID from a resolved catalog.
func FindAgent(agents []AgentDef, id string) (AgentDef, bool) {
	for _, agent := range agents {
		if agent.ID == id {
			return agent, true
		}
	}
	return AgentDef{}, false
}

// ApplyBuiltinModelOverride applies optional per-request model and effort
// overrides to one resolved builtin AgentDef. Empty overrides leave def
// unchanged. The model alias allowlist and effort sets come from the shared
// builtinModels catalog; the result is frozen into a Worker by callers and is
// never written back to config.json.
func ApplyBuiltinModelOverride(def AgentDef, model, effort string) (AgentDef, error) {
	var err error
	if model, err = validateAgentField("model", model); err != nil {
		return def, err
	}
	if effort, err = validateAgentField("effort", effort); err != nil {
		return def, err
	}
	if model == "" && effort == "" {
		return def, nil
	}
	if def.Executor != executorBuiltin {
		return def, fmt.Errorf("model and effort overrides are only supported for builtin agents")
	}
	out := def
	effectiveAlias := def.ModelAlias
	if effectiveAlias == "" {
		effectiveAlias = def.ModelID
	}
	var allowedEfforts []string
	if model != "" {
		mdl, ok := LookupModel(model)
		if !ok {
			return def, fmt.Errorf("model must be one of %s", strings.Join(catalogAliases(), ", "))
		}
		out.Provider, out.ModelAlias, out.ModelName, out.ModelID = mdl.Provider, mdl.Alias, mdl.Name, mdl.ModelID
		effectiveAlias = mdl.Alias
		allowedEfforts = mdl.Efforts
	} else if mdl, ok := LookupModel(def.ModelAlias); ok {
		allowedEfforts = mdl.Efforts
	} else if spec, ok := provider.Lookup(def.Provider, def.ModelID); ok {
		allowedEfforts = spec.Efforts
	}
	if effort != "" {
		if len(allowedEfforts) == 0 {
			return def, fmt.Errorf("effort is not supported for model %q", effectiveAlias)
		}
		if !containsString(allowedEfforts, effort) {
			return def, fmt.Errorf("effort must be one of %s for model %q", strings.Join(allowedEfforts, ", "), effectiveAlias)
		}
		out.Effort = effort
		return out, nil
	}
	if model != "" && !containsString(allowedEfforts, out.Effort) {
		if spec, ok := provider.Lookup(out.Provider, out.ModelID); ok && containsString(allowedEfforts, spec.DefaultEffort) {
			out.Effort = spec.DefaultEffort
		} else if len(allowedEfforts) > 0 {
			out.Effort = allowedEfforts[0]
		}
	}
	return out, nil
}

func tierSpecForProfileID(id string) (tierSpec, bool) {
	for _, spec := range tierSpecs {
		if id == spec.Tier || id == "omp-"+spec.Tier {
			return spec, true
		}
	}
	return tierSpec{}, false
}

// OmpRoleForProfileID maps a built-in tier/builtin-or-omp profile ID to the
// omp model role, or "" for legacy/unknown IDs.
func OmpRoleForProfileID(id string) string {
	if spec, ok := tierSpecForProfileID(id); ok {
		return spec.Role
	}
	return ""
}

// PromptForProfileID returns the code-owned tier prompt for a profile ID,
// falling back to the good tier prompt for legacy/unknown IDs.
func PromptForProfileID(id string) string {
	if spec, ok := tierSpecForProfileID(id); ok {
		return spec.Prompt
	}
	good, _ := findTierSpec("good")
	return good.Prompt
}

func containsString(values []string, want string) bool {
	for _, value := range values {
		if value == want {
			return true
		}
	}
	return false
}
