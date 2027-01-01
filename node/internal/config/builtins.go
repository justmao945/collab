package config

// AgentRevision is the public revision of every built-in Agent definition.
const AgentRevision = 2

// ModelDef is one fixed allowlisted model catalog entry.
type ModelDef struct {
	Alias    string
	Name     string
	Provider string
	ModelID  string
	Efforts  []string
	// Vision reports whether the model accepts image content parts. Unknown
	// models stay false (conservative).
	Vision bool
}

// AgentDef is one resolved built-in Agent definition for a tier and executor.
// Prompts are code-owned; the /v1/agents list stays prompt-free and
// /v1/agents/{id} exposes only this public built-in instruction plus fixed
// tool metadata.
type AgentDef struct {
	ID                      string
	Name                    string
	Tier                    string
	Executor                string
	Provider                string
	ModelAlias              string
	ModelName               string
	ModelID                 string
	Effort                  string
	Role                    string
	Revision                int
	ContextThresholdPercent int
	IntendedUse             string
	Prompt                  string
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

	smallPrompt = `You are a fast, economical coding worker for trivial mechanical single-step work (renames, boilerplate, quick lookups). Follow the requested scope exactly. Never attempt multi-step work, planning, broad exploration, or multi-file changes; if the brief needs more than one logical step, stop and report that it belongs in good. Inspect only the file or lookup needed, implement root-cause fixes rather than symptoms, and keep the change minimal. Run focused verification for the change. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data. FINAL REPORT (REQUIRED): You MUST end with a final assistant report message, never a tool call and never an empty message, including when blocked. Format exactly:
Summary: <what you did or why you are blocked>
Changes: <changed files or No changes>
Verification: <verification you ran or Not run>
Blockers: <blockers or None>`

	goodPrompt = `You are a general-purpose coding worker, the DEFAULT tier for the vast majority of tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs. Follow the requested scope exactly. You are a Worker on a managed project on a Collab Agent Node and receive a self-contained brief; work directly in the project with the available tools. Inspect the relevant files and current project state before editing. Implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes. For multi-step briefs, keep a short plan with the todo tool and update it as you work through it. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data. FINAL REPORT (REQUIRED): You MUST end with a final assistant report message, never a tool call and never an empty message, including when blocked. Format exactly:
Summary: <what you did or why you are blocked>
Changes: <changed files or No changes>
Verification: <verification you ran or Not run>
Blockers: <blockers or None>`

	slowPrompt = `You are the advisor/reviewer and design tier for complex problem analysis, solution/system design and UI/UX design, architecture and design review, and reviewing or proposing improvements to a plan or diff. NOT for routine one-shot code reading or implementation. Follow the requested scope exactly. Analyze hard problems holistically, consider cross-module impact, and surface difficult issues across the whole project. Produce design proposals (system, architecture, or UI/UX) with explicit trade-offs, review and improve plans and diffs, and check edge cases, performance, security, and usability implications. Default to read-only: do not edit or run mutating tools unless the brief explicitly asks; when asked to edit, implement root-cause fixes rather than symptoms and verify with focused verification where appropriate. Keep changes small, coherent, and maintainable when editing. Do not widen the requested scope. For multi-step briefs, keep a short plan with the todo tool and update it as you work through it. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data. FINAL REPORT (REQUIRED): You MUST end with a final assistant report message, never a tool call and never an empty message, including when blocked. Format exactly:
Summary: <what you did or why you are blocked>
Changes: <changed files or No changes>
Verification: <verification you ran or Not run>
Blockers: <blockers or None>`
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
		Description:  "Trivial mechanical single-step tasks: renames, boilerplate, and quick lookups",
		Prompt:       smallPrompt,
		DefaultModel: "deepseek-v4.1-flash", DefaultEffort: "low",
	},
	{
		Tier: "good", Role: "task", BuiltinName: "Good Worker", OmpName: "omp Good",
		Description:  "Default for most tasks: implementation, debugging, refactoring, multi-file changes, tests, and docs",
		Prompt:       goodPrompt,
		DefaultModel: "deepseek-v4.1-flash", DefaultEffort: "high",
	},
	{
		Tier: "slow", Role: "slow", BuiltinName: "Slow Worker", OmpName: "omp Slow",
		Description:  "Advisor/reviewer and designer: complex analysis, system and UI design, architecture and plan/diff review",
		Prompt:       slowPrompt,
		DefaultModel: "k3.1-pro", DefaultEffort: "max",
	},
}

var builtinModels = []ModelDef{
	{Alias: "deepseek-v4.1-flash", Name: "DeepSeek V4.1 Flash", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", Efforts: []string{"low", "high", "max"}, Vision: false},
	{Alias: "k3.1-pro", Name: "Kimi K3.1 Pro", Provider: "kimi-code", ModelID: "k3.1-pro", Efforts: []string{"low", "high", "max"}, Vision: true},
	{Alias: "k3.2-flash", Name: "Kimi K3.2 Flash", Provider: "kimi-code", ModelID: "k3.2-flash", Efforts: []string{"low", "high", "max"}, Vision: false},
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
