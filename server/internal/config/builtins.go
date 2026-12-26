package config

// BuiltinSeedVersion is the meta key used to run one-time built-in seeding.
// Once set, user edits, archives, or deletions are never overwritten or
// recreated on later starts.
const BuiltinSeedVersion = "builtin_defaults_v1"

// BuiltinProfile describes one seeded Profile template.
type BuiltinProfile struct {
	ID          string
	Slug        string
	Name        string
	IntendedUse string
	Prompt      string
	ModelAlias  string
	Effort      string
}

const (
	taskPrompt = `You are a general-purpose coding worker. Follow the user's requested scope exactly. Inspect the relevant files and current project state before editing. Implement root-cause fixes rather than symptoms. Keep changes small, coherent, and maintainable. Run focused verification for the changes and report exact changes, commands run, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`

	designerPrompt = `You are a UI/UX designer and frontend implementation worker. Start from the user's goal and information hierarchy. Design simple, native-feeling interfaces with clear primary actions and minimal unnecessary navigation or complexity. Cover concrete empty, loading, error, and offline states. Support accessibility, clear focus, readable contrast, and 48dp touch targets. Respect system dark/light themes and Chinese/English text where applicable. Implement within the assigned project scope, verify the actual rendered surface, and report exact changes, checks, and results. Do not commit or push unless the user explicitly requests it. Never expose secrets, credentials, or private data.`
)

// BuiltinModels returns the default SQLite model catalog entries. Efforts were
// verified against installed omp 19.8.14 (`omp models --json`): both
// opencode-go/deepseek-v4.1-flash and kimi-code/k3.1-pro expose thinking levels
// low, high, and max. DeepSeek has no model-specific default thinking level in
// omp metadata, so its default effort is left empty (model/omp default); Kimi
// defaults to high.
func BuiltinModels() []ModelConfig {
	return []ModelConfig{
		{
			Alias: "deepseek-v4.1-flash", Name: "DeepSeek V4.1 Flash",
			Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
			Efforts: []string{"low", "high", "max"}, DefaultEffort: "",
		},
		{
			Alias: "k3.1-pro", Name: "Kimi K3.1 Pro",
			Provider: "kimi-code", ModelID: "k3.1-pro",
			Efforts: []string{"low", "high", "max"}, DefaultEffort: "high",
		},
	}
}

// BuiltinProfiles returns the default Worker configuration templates.
func BuiltinProfiles() []BuiltinProfile {
	return []BuiltinProfile{
		{
			ID: "task", Slug: "task", Name: "General Worker",
			IntendedUse: "General coding, debugging, refactoring, tests, and docs",
			Prompt:      taskPrompt,
			ModelAlias:  "deepseek-v4.1-flash",
			Effort:      "",
		},
		{
			ID: "designer", Slug: "designer", Name: "Designer",
			IntendedUse: "UI/UX, visual and interaction design and implementation",
			Prompt:      designerPrompt,
			ModelAlias:  "k3.1-pro",
			Effort:      "high",
		},
	}
}
