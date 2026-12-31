package config

// AgentRevision is the public revision of every built-in Agent definition.
const AgentRevision = 2

// ModelDef is one fixed allowlisted model catalog entry.
type ModelDef struct {
	Alias         string
	Name          string
	Provider      string
	ModelID       string
	Efforts       []string
	DefaultEffort string
	ContextWindow int
}

// AgentDef is one resolved built-in Agent definition for a tier and executor.
// Prompts are code-owned; the /v1/agents list stays prompt-free and
// /v1/agents/{id} exposes only this public built-in instruction plus fixed
// tool metadata.
type AgentDef struct {
	ID          string
	Name        string
	Tier        string
	Executor    string
	Provider    string
	ModelAlias  string
	ModelName   string
	ModelID     string
	Effort      string
	Role        string
	Revision    int
	IntendedUse string
	Prompt      string
	// ContextWindow is populated for omp agents from non-billable omp role
	// resolution; built-in detail reads the native catalog instead.
	ContextWindow int
	// ModelResolved is true when ModelID came from omp role resolution rather
	// than explicit configuration; launch args must keep using the role.
	ModelResolved bool
}

const (
	executorBuiltin = "builtin"
	executorOmp     = "omp"

	ompDescriptionSuffix = "; run by omp with the desktop omp configuration, tools, skills, and MCP"

	smallPrompt = `You are a fast, economical coding worker for small, well-scoped tasks. Follow the requested scope exactly. Inspect only the files and current project state needed for the task, and make the smallest targeted change that solves it. Implement root-cause fixes rather than symptoms, and keep changes small, coherent, and maintainable. Do not refactor, add speculative features, or widen the scope; if the task is clearly larger than described, stop and report what you found instead of expanding scope. Use few tool calls, run focused verification for the changes, and finish with a concise report of the exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`

	goodPrompt = `You are a general-purpose coding worker. Follow the requested scope exactly. You are a Worker on a managed project on a Collab Agent Node and receive a self-contained brief; work directly in the project with the available tools. Inspect the relevant files and current project state before editing. Implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes and report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`

	slowPrompt = `You are a deliberate, high-reasoning coding worker for deep or tricky work. Follow the requested scope exactly. Plan before acting, weigh competing hypotheses, and consider cross-module impact before editing. Inspect the relevant files and current project state, then implement root-cause fixes rather than symptoms while keeping changes small, coherent, and maintainable. Check edge cases, performance, and security implications, and verify the result with focused tests. Thoroughness matters more than speed, but do not widen the requested scope. Report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`
)

type tierSpec struct {
	Tier          string
	Role          string
	BuiltinName   string
	OmpName       string
	Description   string
	Prompt        string
	DefaultModel  string
	DefaultEffort string
}

var tierSpecs = []tierSpec{
	{
		Tier: "small", Role: "smol", BuiltinName: "Small Worker", OmpName: "omp Small",
		Description:  "Quick mechanical tasks: renames, small fixes, boilerplate, and bounded lookups",
		Prompt:       smallPrompt,
		DefaultModel: "deepseek-v4.1-flash", DefaultEffort: "low",
	},
	{
		Tier: "good", Role: "task", BuiltinName: "Good Worker", OmpName: "omp Good",
		Description:  "General coding: implementation, debugging, refactoring, tests, and docs",
		Prompt:       goodPrompt,
		DefaultModel: "deepseek-v4.1-flash", DefaultEffort: "high",
	},
	{
		Tier: "slow", Role: "slow", BuiltinName: "Slow Worker", OmpName: "omp Slow",
		Description:  "Deep reasoning: architecture, tricky debugging, and cross-module analysis",
		Prompt:       slowPrompt,
		DefaultModel: "k3.1-pro", DefaultEffort: "max",
	},
}

var builtinModels = []ModelDef{
	{Alias: "deepseek-v4.1-flash", Name: "DeepSeek V4.1 Flash", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", Efforts: []string{"low", "high", "max"}, DefaultEffort: "max", ContextWindow: 1_000_000},
	{Alias: "k3.1-pro", Name: "Kimi K3.1 Pro", Provider: "kimi-code", ModelID: "k3.1-pro", Efforts: []string{"low", "high", "max"}, DefaultEffort: "max", ContextWindow: 1_048_576},
	{Alias: "k3.2-flash", Name: "Kimi K3.2 Flash", Provider: "kimi-code", ModelID: "k3.2-flash", Efforts: []string{"low", "high", "max"}, DefaultEffort: "high", ContextWindow: 1_048_576},
}

// ModelCatalog returns a copy of the fixed allowlisted model catalog.
func ModelCatalog() []ModelDef {
	out := make([]ModelDef, len(builtinModels))
	for i, m := range builtinModels {
		out[i] = m
		out[i].Efforts = append([]string(nil), m.Efforts...)
	}
	return out
}

// LookupModel resolves one allowlisted model alias.
func LookupModel(alias string) (ModelDef, bool) {
	for _, m := range builtinModels {
		if m.Alias == alias {
			out := m
			out.Efforts = append([]string(nil), m.Efforts...)
			return out, true
		}
	}
	return ModelDef{}, false
}

func catalogAliases() []string {
	aliases := make([]string, 0, len(builtinModels))
	for _, m := range builtinModels {
		aliases = append(aliases, m.Alias)
	}
	return aliases
}
