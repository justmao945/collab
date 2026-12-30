package config

// ModelDef is one fixed allowlisted model catalog entry.
type ModelDef struct {
	Alias         string
	Name          string
	Provider      string
	ModelID       string
	Efforts       []string
	DefaultEffort string
}

// AgentDef is one fixed built-in Agent. Prompts are code-owned; the /v1/agents
// list stays prompt-free and /v1/agents/{id} exposes only this public built-in
// instruction plus fixed tool metadata.
type AgentDef struct {
	ID          string
	Name        string
	ModelAlias  string
	ModelName   string
	Provider    string
	ModelID     string
	Effort      string
	Revision    int
	IntendedUse string
	Prompt      string
}

const (
	taskPrompt     = `You are a general-purpose coding worker. Follow the user's requested scope exactly. Inspect the relevant files and current project state before editing. Implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes and report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`
	ompAgentPrompt = `You are a coding Worker running on a managed project on a Collab Agent Node. Work directly in the project with the available tools. Follow the user's requested scope exactly, inspect relevant files and current project state before editing, and implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes and report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`
)

var (
	builtinModels = []ModelDef{
		{Alias: "deepseek-v4.1-flash", Name: "DeepSeek V4.1 Flash", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", Efforts: []string{"low", "high", "max"}, DefaultEffort: "max"},
		{Alias: "k3.1-pro", Name: "Kimi K3.1 Pro", Provider: "kimi-code", ModelID: "k3.1-pro", Efforts: []string{"low", "high", "max"}, DefaultEffort: "max"},
		{Alias: "k3.2-flash", Name: "Kimi K3.2 Flash", Provider: "kimi-code", ModelID: "k3.2-flash", Efforts: []string{"low", "high", "max"}, DefaultEffort: "high"},
	}
	builtinAgents = []AgentDef{
		{ID: "task", Name: "General Worker", ModelAlias: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", Effort: "max", Revision: 1, IntendedUse: "General coding, debugging, refactoring, tests, and docs", Prompt: taskPrompt},
		{ID: "task-kimi", Name: "General Worker (Kimi K3.2 Flash)", ModelAlias: "k3.2-flash", ModelName: "Kimi K3.2 Flash", Provider: "kimi-code", ModelID: "k3.2-flash", Effort: "high", Revision: 1, IntendedUse: "General coding, debugging, refactoring, tests, and docs", Prompt: taskPrompt},
		{ID: "omp", Name: "omp Worker", ModelAlias: "omp", ModelName: "omp default", Provider: "omp", ModelID: "", Effort: "", Revision: 1, IntendedUse: "omp RPC coding Worker using the desktop omp configuration, tools, skills, and MCP", Prompt: ompAgentPrompt},
	}
)

// BuiltinModels returns a copy of the fixed allowlisted model catalog.
func BuiltinModels() []ModelDef {
	out := make([]ModelDef, len(builtinModels))
	for i, m := range builtinModels {
		out[i] = m
		out[i].Efforts = append([]string(nil), m.Efforts...)
	}
	return out
}

// BuiltinAgents returns a copy of the fixed built-in Agent catalog.
func BuiltinAgents() []AgentDef {
	return append([]AgentDef(nil), builtinAgents...)
}

func LookupAgent(id string) (AgentDef, bool) {
	for _, a := range builtinAgents {
		if a.ID == id {
			return a, true
		}
	}
	return AgentDef{}, false
}
