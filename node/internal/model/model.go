package model

import (
	"encoding/json"
	"sort"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"collab/node/internal/provider"
	"collab/node/internal/redact"
)

// ProjectDetail is the read-only public Workspace shape.
type ProjectDetail struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Root          string `json:"root"`
	ActiveWorkers int    `json:"activeWorkers"`
}

// WorkerUsageState is the node-only measured accumulator behind public summary usage metrics.
type WorkerUsageState struct {
	Input          int     `json:"input"`
	Output         int     `json:"output"`
	Cache          int     `json:"cache"`
	UsageRounds    int     `json:"usageRounds"`
	ReportedRounds int     `json:"reportedRounds"`
	Context        int     `json:"context,omitempty"`
	MeasuredTokens int     `json:"measuredTokens,omitempty"`
	GenerationMs   int64   `json:"generationMs,omitempty"`
	Retries        int     `json:"retries,omitempty"`
	FailureClass   string  `json:"failureClass,omitempty"`
	ImagesDropped  bool    `json:"imagesDropped,omitempty"`
	ToolLatencyMs  []int64 `json:"toolLatencyMs,omitempty"`
}

// MaxToolLatencySamples bounds retained per-Worker tool latency samples used for public p50/max stats.
const MaxToolLatencySamples = 256

// MaxWorkerToolStats bounds retained per-Worker tool call counts.
const MaxWorkerToolStats = 16

// ToolStat is one bounded internal tool-call counter for a Worker.
type ToolStat struct {
	Name  string `json:"name"`
	Count int    `json:"count"`
}

// RecordToolStat increments the bounded per-Worker tool count for name.
func RecordToolStat(stats []ToolStat, name string) []ToolStat {
	if name == "" {
		return stats
	}
	for i := range stats {
		if stats[i].Name == name {
			stats[i].Count++
			return stats
		}
	}
	if len(stats) >= MaxWorkerToolStats {
		return stats
	}
	return append(stats, ToolStat{Name: name, Count: 1})
}

// RecordToolLatency appends one measured tool latency sample, keeping the most recent bounded window.
func (s *WorkerUsageState) RecordToolLatency(ms int64) {
	if ms < 0 {
		ms = 0
	}
	s.ToolLatencyMs = append(s.ToolLatencyMs, ms)
	if len(s.ToolLatencyMs) > MaxToolLatencySamples {
		s.ToolLatencyMs = append([]int64{}, s.ToolLatencyMs[len(s.ToolLatencyMs)-MaxToolLatencySamples:]...)
	}
}

// ToolLatencySummary returns p50 and max in milliseconds for the retained
// samples, or zero values when none were recorded.
func (s WorkerUsageState) ToolLatencySummary() (p50, max int64) {
	if len(s.ToolLatencyMs) == 0 {
		return 0, 0
	}
	sorted := append([]int64(nil), s.ToolLatencyMs...)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i] < sorted[j] })
	max = sorted[len(sorted)-1]
	p50 = sorted[(len(sorted)-1)*50/100]
	return p50, max
}

// RecordRound counts every successful provider round in UsageRounds. Token,
// context, and timing totals use only rounds that reported usage; ReportedRounds
// records whether any such block was seen. Returns whether usage was reported.
func (s *WorkerUsageState) RecordRound(promptTokens, completionTokens, cacheHitTokens int, reported bool, generationMs int64) bool {
	s.UsageRounds++
	if !reported {
		return false
	}
	s.ReportedRounds++
	if promptTokens < 0 {
		promptTokens = 0
	}
	if completionTokens < 0 {
		completionTokens = 0
	}
	if cacheHitTokens < 0 {
		cacheHitTokens = 0
	}
	s.Input += promptTokens
	s.Output += completionTokens
	s.Cache += cacheHitTokens
	s.Context = promptTokens
	if completionTokens > 0 && generationMs > 0 {
		s.MeasuredTokens += completionTokens
		s.GenerationMs += generationMs
	}
	return true
}

// MaxWorkerTitleRunes bounds the user-supplied short task title.
const MaxWorkerTitleRunes = 80

// ValidWorkerTitle reports whether s is a non-empty short task title within the
// rune bound and free of control characters.
func ValidWorkerTitle(s string) bool {
	if s == "" || utf8.RuneCountInString(s) > MaxWorkerTitleRunes {
		return false
	}
	for _, r := range s {
		if unicode.IsControl(r) {
			return false
		}
	}
	return true
}

// Worker is the internal full Worker state. It is never serialized to clients;
// only WorkerSummary is public. Fields such as Brief/Result/paths/evidence stay
// inside Node task files for recovery and desktop inspection.
type Worker struct {
	ID              string       `json:"id"`
	ProjectID       string       `json:"projectId"`
	ProfileID       string       `json:"profileId"`
	ProfileRevision int          `json:"profileRevision"`
	Name            string       `json:"name"`
	Title           string       `json:"title"`
	ModelAlias      string       `json:"modelAlias"`
	ModelName       string       `json:"modelName"`
	Effort          string       `json:"effort"`
	Brief           string       `json:"brief"`
	Status          string       `json:"status"`
	CurrentActivity string       `json:"currentActivity"`
	Turn            int          `json:"turn"`
	CreatedAt       string       `json:"createdAt"`
	UpdatedAt       string       `json:"updatedAt"`
	StartedAt       string       `json:"startedAt,omitempty"`
	FinishedAt      string       `json:"finishedAt,omitempty"`
	ContextWindow   int          `json:"contextWindow,omitempty"`
	Usage           WorkerUsage  `json:"usage"`
	Result          string       `json:"result"`
	Error           string       `json:"error"`
	ChangedPaths    []string     `json:"changedPaths"`
	TestEvidence    []string     `json:"testEvidence"`
	Todos           []WorkerTodo `json:"todos,omitempty"`
}

// WorkerTodo is one item of a Worker's self-maintained plan written by the
// todo tool. It is persisted on the Worker record and never exposed verbatim
// except via bounded summary counts/current item.
type WorkerTodo struct {
	Content string `json:"content"`
	Status  string `json:"status"`
}

// WorkerRecord is the node-only persisted record. Frozen names/root let
// terminal history remain meaningful after Workspace deletion.
type WorkerRecord struct {
	Worker
	ProjectName             string           `json:"projectName,omitempty"`
	ProjectRoot             string           `json:"projectRoot,omitempty"`
	ProfileName             string           `json:"profileName,omitempty"`
	ProfilePrompt           string           `json:"profilePrompt,omitempty"`
	SessionID               string           `json:"sessionId,omitempty"`
	Tier                    string           `json:"tier,omitempty"`
	Executor                string           `json:"executor,omitempty"`
	Provider                string           `json:"provider,omitempty"`
	ModelID                 string           `json:"modelId,omitempty"`
	ContextThresholdPercent int              `json:"contextThresholdPercent,omitempty"`
	OmpResolvedModel        bool             `json:"ompResolvedModel,omitempty"`
	UsageState              WorkerUsageState `json:"usageState"`
	Skills                  []SkillSnapshot  `json:"skills,omitempty"`
	MCP                     *MCPSnapshot     `json:"mcp,omitempty"`
	ToolStats               []ToolStat       `json:"toolStats,omitempty"`
}

// SkillSnapshot is the internal frozen skill catalog entry persisted with a
// native Worker. It is never exposed through public APIs.
type SkillSnapshot struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Source      string `json:"source"`
	Dir         string `json:"dir"`
	SHA256      string `json:"sha256"`
}

// MCPSnapshot is the internal frozen MCP configuration/tool digest persisted
// with a native Worker so resume can detect config or tool changes.
type MCPSnapshot struct {
	ConfigHash string `json:"configHash"`
	ToolsHash  string `json:"toolsHash"`
}

func (r *WorkerRecord) SyncUsage() {
	r.Usage = r.UsageState.Snapshot()
}

// WorkerUsage is the internal measured usage snapshot persisted on Worker.
// Nil pointers mean "unavailable/not reported"; values are never fabricated.
type WorkerUsage struct {
	Context    *int     `json:"context"`
	OutputRate *float64 `json:"outputRate"`
	Input      *int     `json:"input"`
	Output     *int     `json:"output"`
	Cache      *int     `json:"cache"`
	CacheRate  *float64 `json:"cacheRate"`
	Requests   *int     `json:"requests"`
}

func (s WorkerUsageState) Snapshot() WorkerUsage {
	requests := s.UsageRounds
	u := WorkerUsage{Requests: &requests}
	if s.ReportedRounds > 0 {
		input, output, cache := s.Input, s.Output, s.Cache
		u.Input, u.Output, u.Cache = &input, &output, &cache
		if s.Input > 0 {
			rate := float64(s.Cache) / float64(s.Input) * 100
			u.CacheRate = &rate
		}
		if s.Context > 0 {
			context := s.Context
			u.Context = &context
		}
		if s.MeasuredTokens > 0 && s.GenerationMs > 0 {
			rate := float64(s.MeasuredTokens) / (float64(s.GenerationMs) / 1000)
			if rate > 0 {
				u.OutputRate = &rate
			}
		}
	}
	return u
}

// WorkerSummaryUsage is the public measured usage block. Unavailable metrics
// are JSON null rather than fabricated zeros.
type WorkerSummaryUsage struct {
	ContextTokens         *int     `json:"contextTokens"`
	ContextWindow         *int     `json:"contextWindow"`
	InputTokens           *int     `json:"inputTokens"`
	OutputTokens          *int     `json:"outputTokens"`
	CachedInputTokens     *int     `json:"cachedInputTokens"`
	Requests              *int     `json:"requests"`
	OutputTokensPerSecond *float64 `json:"outputTokensPerSecond"`
}

// WorkerSummaryCounts are real counts only; pass/fail counts are not inferred.
type WorkerSummaryCounts struct {
	ChangedFiles int `json:"changedFiles"`
	TestEvidence int `json:"testEvidence"`
}

// WorkerSummaryTodoCounts are real todo state counts.
type WorkerSummaryTodoCounts struct {
	Pending    int `json:"pending"`
	InProgress int `json:"inProgress"`
	Completed  int `json:"completed"`
}

// WorkerSummaryToolLatency is p50/max tool call latency in milliseconds.
type WorkerSummaryToolLatency struct {
	P50 int64 `json:"p50"`
	Max int64 `json:"max"`
}

// WorkerSummary is the only public Worker DTO (list, detail, create, steer,
// abort). It never includes prompt/result/brief/messages/tool output/paths or
// evidence arrays.
type WorkerSummary struct {
	ID              string                   `json:"id"`
	Name            string                   `json:"name"`
	Title           string                   `json:"title"`
	ProjectID       string                   `json:"projectId"`
	ProjectName     string                   `json:"projectName"`
	ProfileID       string                   `json:"profileId"`
	ProfileName     string                   `json:"profileName"`
	ProfileRevision int                      `json:"profileRevision"`
	Tier            string                   `json:"tier"`
	Executor        string                   `json:"executor"`
	ModelAlias      string                   `json:"modelAlias"`
	ModelName       string                   `json:"modelName"`
	Effort          string                   `json:"effort"`
	Status          string                   `json:"status"`
	CreatedAt       string                   `json:"createdAt"`
	UpdatedAt       string                   `json:"updatedAt"`
	StartedAt       string                   `json:"startedAt,omitempty"`
	FinishedAt      string                   `json:"finishedAt,omitempty"`
	ElapsedMs       int64                    `json:"elapsedMs"`
	Turn            int                      `json:"turn"`
	CurrentActivity string                   `json:"currentActivity,omitempty"`
	Phase           string                   `json:"phase,omitempty"`
	Error           string                   `json:"error"`
	Usage           WorkerSummaryUsage       `json:"usage"`
	Counts          WorkerSummaryCounts      `json:"counts"`
	ToolLatencyMs   WorkerSummaryToolLatency `json:"toolLatencyMs"`
	Retries         int                      `json:"retries"`
	FailureClass    string                   `json:"failureClass"`
	ImagesDropped   bool                     `json:"imagesDropped"`
	CostUsd         float64                  `json:"costUsd"`
	TodoCounts      WorkerSummaryTodoCounts  `json:"todoCounts"`
	CurrentTodo     string                   `json:"currentTodo"`
}

func parseTime(v string) (time.Time, bool) {
	if strings.TrimSpace(v) == "" {
		return time.Time{}, false
	}
	t, err := time.Parse(time.RFC3339Nano, v)
	if err != nil {
		return time.Time{}, false
	}
	return t, true
}

func (r WorkerRecord) Summary(now time.Time) WorkerSummary {
	statusActive := r.Status == "queued" || r.Status == "running"
	tier := r.Tier
	if tier == "" {
		tier = tierFromProfileID(r.ProfileID)
	}
	s := WorkerSummary{
		ID: r.ID, Name: r.Name, Title: r.Title,
		ProjectID: r.ProjectID, ProjectName: r.ProjectName,
		ProfileID: r.ProfileID, ProfileName: r.ProfileName, ProfileRevision: r.ProfileRevision,
		Tier: tier, Executor: r.Executor,
		ModelAlias: r.ModelAlias, ModelName: r.ModelName, Effort: r.Effort,
		Status: r.Status, CreatedAt: r.CreatedAt, UpdatedAt: r.UpdatedAt,
		StartedAt: r.StartedAt, FinishedAt: r.FinishedAt, Turn: r.Turn,
		Counts: WorkerSummaryCounts{ChangedFiles: len(r.ChangedPaths), TestEvidence: len(r.TestEvidence)},
		Usage:  r.summaryUsage(),
	}
	p50, maxLatency := r.UsageState.ToolLatencySummary()
	s.ToolLatencyMs = WorkerSummaryToolLatency{P50: p50, Max: maxLatency}
	s.Retries = r.UsageState.Retries
	s.FailureClass = r.UsageState.FailureClass
	s.ImagesDropped = r.UsageState.ImagesDropped
	s.CostUsd = provider.CostUSD(r.Provider, r.ModelID, r.UsageState.Input, r.UsageState.Output, r.UsageState.Cache)
	s.TodoCounts, s.CurrentTodo = SummarizeTodos(r.Todos)
	if statusActive {
		s.CurrentActivity = r.CurrentActivity
		s.Phase = workerPhase(r.Status, r.CurrentActivity)
	}
	if r.Error != "" {
		s.Error = redact.Message(r.Error, 500)
	}
	if start, ok := parseTime(r.StartedAt); ok {
		end := now
		if t, ok := parseTime(r.FinishedAt); ok {
			end = t
		}
		ms := end.Sub(start).Milliseconds()
		if ms > 0 {
			s.ElapsedMs = ms
		}
	}
	return s
}

// tierFromProfileID infers the tier for legacy records without a frozen tier:
// known tier/builtin-or-omp IDs map directly; legacy/unknown IDs fall back to
// the default good tier.
func tierFromProfileID(id string) string {
	id = strings.TrimPrefix(strings.TrimSpace(id), "omp-")
	switch id {
	case "small", "good", "slow":
		return id
	default:
		return "good"
	}
}

// workerPhase derives the stats-only activity phase for an active Worker.
func workerPhase(status, activity string) string {
	if status == "queued" {
		return "waiting"
	}
	if status != "running" {
		return ""
	}
	if activity == "Waiting" {
		return "waiting"
	}
	if strings.HasPrefix(activity, "Running ") {
		return "working"
	}
	return "thinking"
}

// SummarizeTodos returns real per-status counts and the current item (first
// in-progress item, else first pending), bounded to 120 characters.
func SummarizeTodos(todos []WorkerTodo) (WorkerSummaryTodoCounts, string) {
	var counts WorkerSummaryTodoCounts
	current := ""
	for _, item := range todos {
		switch item.Status {
		case "pending":
			counts.Pending++
			if current == "" {
				current = item.Content
			}
		case "in_progress":
			counts.InProgress++
		case "completed":
			counts.Completed++
		}
	}
	// Prefer the first in-progress item over any pending item.
	for _, item := range todos {
		if item.Status == "in_progress" {
			current = item.Content
			break
		}
	}
	current = strings.TrimSpace(current)
	if utf8.RuneCountInString(current) > 120 {
		runes := []rune(current)
		current = string(runes[:120])
	}
	return counts, current
}

func (r WorkerRecord) summaryUsage() WorkerSummaryUsage {
	var u WorkerSummaryUsage
	if r.ContextWindow > 0 {
		v := r.ContextWindow
		u.ContextWindow = &v
	}
	snap := r.UsageState.Snapshot()
	u.ContextTokens = snap.Context
	u.InputTokens = snap.Input
	u.OutputTokens = snap.Output
	u.CachedInputTokens = snap.Cache
	u.Requests = snap.Requests
	u.OutputTokensPerSecond = snap.OutputRate
	return u
}

// Device is one paired Android device record. Only token hashes are stored.
type Device struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	TokenHash  string `json:"tokenHash,omitempty"`
	CreatedAt  string `json:"createdAt"`
	LastSeenAt string `json:"lastSeenAt"`
	RevokedAt  string `json:"revokedAt"`
}

// WorkerSteer is one accepted and optionally applied steer.
type WorkerSteer struct {
	RequestID  string `json:"requestId"`
	WorkerID   string `json:"workerId"`
	Message    string `json:"message"`
	AcceptedAt string `json:"acceptedAt"`
	AppliedAt  string `json:"appliedAt"`
}

// IdempotencyRecord is a completed or in-flight request record. In-flight
// records are process-memory only; completed ones live in the task file.
type IdempotencyRecord struct {
	RequestID   string
	Action      string
	RequestHash string
	StatusCode  int
	Response    []byte
	Completed   bool
}

func (s WorkerSummary) MarshalJSON() ([]byte, error) {
	type alias WorkerSummary
	return json.Marshal(alias(s))
}

// NormalizeWorker ensures internal arrays encode as [] rather than null.
func NormalizeWorker(w *Worker) {
	if w.ChangedPaths == nil {
		w.ChangedPaths = []string{}
	}
	if w.TestEvidence == nil {
		w.TestEvidence = []string{}
	}
}
