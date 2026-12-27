package model

import "encoding/json"

type ProjectDetail struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Root          string `json:"root"`
	MaxWorkers    int    `json:"maxWorkers"`
	ActiveWorkers int    `json:"activeWorkers"`
	Revision      int    `json:"revision"`
}

type CatalogModel struct {
	Alias         string   `json:"alias"`
	Name          string   `json:"name"`
	Provider      string   `json:"provider"`
	ModelID       string   `json:"modelId"`
	Efforts       []string `json:"efforts"`
	DefaultEffort string   `json:"defaultEffort"`
}

type NodeModel struct {
	CatalogModel
	Revision int `json:"revision"`
}

type Profile struct {
	ID          string `json:"id"`
	Slug        string `json:"slug"`
	Name        string `json:"name"`
	IntendedUse string `json:"intendedUse"`
	Prompt      string `json:"prompt"`
	ModelAlias  string `json:"modelAlias"`
	Effort      string `json:"effort"`
	Revision    int    `json:"revision"`
	Archived    bool   `json:"archived"`
}

// WorkerUsage is the public, provider-reported usage of one Worker. Context is
// the latest reported prompt size (absent until a round reports usage), and
// OutputRate is the measured completion rate across rounds with both provider
// completion tokens and a positive output interval (absent when not measurable).
type WorkerUsage struct {
	Input      int      `json:"input"`
	Output     int      `json:"output"`
	Cache      int      `json:"cache"`
	CacheRate  float64  `json:"cacheRate"`
	Requests   int      `json:"requests"`
	Context    *int     `json:"context,omitempty"`
	OutputRate *float64 `json:"outputRate,omitempty"`
}

// WorkerUsageState is the persisted accumulator behind WorkerUsage. Zero
// context and zero generation timing mean "not reported/not measurable".
type WorkerUsageState struct {
	Input          int   `json:"input"`
	Output         int   `json:"output"`
	Cache          int   `json:"cache"`
	Requests       int   `json:"requests"`
	Context        int   `json:"context,omitempty"`
	MeasuredTokens int   `json:"measuredTokens,omitempty"`
	GenerationMs   int64 `json:"generationMs,omitempty"`
}

// RecordRound adds one provider-reported round. Rounds without a usage block
// are ignored instead of fabricating zeros. Completion tokens only contribute
// to the measured rate when the round also has a positive generation interval;
// tokens from an unmeasurable round still count toward totals.
func (s *WorkerUsageState) RecordRound(promptTokens, completionTokens, cacheHitTokens int, reported bool, generationMs int64) bool {
	if !reported {
		return false
	}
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
	s.Requests++
	s.Context = promptTokens
	if completionTokens > 0 && generationMs > 0 {
		s.MeasuredTokens += completionTokens
		s.GenerationMs += generationMs
	}
	return true
}

// Snapshot derives the public usage shape from the accumulator.
func (s WorkerUsageState) Snapshot() WorkerUsage {
	cacheRate := 0.0
	if s.Input > 0 {
		cacheRate = float64(s.Cache) / float64(s.Input) * 100
	}
	u := WorkerUsage{
		Input:     s.Input,
		Output:    s.Output,
		Cache:     s.Cache,
		CacheRate: cacheRate,
		Requests:  s.Requests,
	}
	if s.Context > 0 {
		ctx := s.Context
		u.Context = &ctx
	}
	if s.MeasuredTokens > 0 && s.GenerationMs > 0 {
		rate := float64(s.MeasuredTokens) / (float64(s.GenerationMs) / 1000)
		if rate > 0 {
			u.OutputRate = &rate
		}
	}
	return u
}

// Worker is the public worker/task snapshot returned by the device and Node Config API.
type Worker struct {
	ID              string      `json:"id"`
	ProjectID       string      `json:"projectId"`
	ProfileID       string      `json:"profileId"`
	ProfileRevision int         `json:"profileRevision"`
	Name            string      `json:"name"`
	ModelAlias      string      `json:"modelAlias"`
	ModelName       string      `json:"modelName"`
	Effort          string      `json:"effort"`
	Brief           string      `json:"brief"`
	Status          string      `json:"status"`
	CurrentActivity string      `json:"currentActivity"`
	Turn            int         `json:"turn"`
	CreatedAt       string      `json:"createdAt"`
	UpdatedAt       string      `json:"updatedAt"`
	StartedAt       string      `json:"startedAt,omitempty"`
	FinishedAt      string      `json:"finishedAt,omitempty"`
	ContextWindow   int         `json:"contextWindow,omitempty"`
	Usage           WorkerUsage `json:"usage"`
	Result          string      `json:"result"`
	Error           string      `json:"error"`
	ChangedPaths    []string    `json:"changedPaths"`
	TestEvidence    []string    `json:"testEvidence"`
}

// WorkerRecord includes node-only fields that must never be exposed to devices.
type WorkerRecord struct {
	Worker
	ProfilePrompt string
	SessionID     string
	Provider      string
	ModelID       string
	UsageState    WorkerUsageState
}

// SyncUsage recomputes the public usage snapshot from the persisted accumulator.
func (r *WorkerRecord) SyncUsage() {
	r.Worker.Usage = r.UsageState.Snapshot()
}

type Event struct {
	Epoch      string          `json:"epoch"`
	Seq        int64           `json:"seq"`
	Type       string          `json:"type"`
	WorkerID   string          `json:"workerId"`
	OccurredAt string          `json:"occurredAt"`
	Data       json.RawMessage `json:"data"`
}

type Snapshot struct {
	Projects []ProjectDetail `json:"projects"`
	Models   []NodeModel     `json:"models"`
	Profiles []Profile       `json:"profiles"`
	Workers  []Worker        `json:"workers"`
	Epoch    string          `json:"epoch"`
	HeadSeq  int64           `json:"headSeq"`
}

type Device struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	CreatedAt  string `json:"createdAt"`
	LastSeenAt string `json:"lastSeenAt"`
	RevokedAt  string `json:"revokedAt"`
	Connected  bool   `json:"connected"`
}

type WorkerSteer struct {
	RequestID  string `json:"requestId"`
	WorkerID   string `json:"workerId"`
	Message    string `json:"message"`
	AcceptedAt string `json:"acceptedAt"`
	AppliedAt  string `json:"appliedAt"`
}

type LogEntry struct {
	ID      int64  `json:"id"`
	Ts      string `json:"ts"`
	Level   string `json:"level"`
	Source  string `json:"source"`
	Message string `json:"message"`
}

type IdempotencyRecord struct {
	RequestID   string
	Action      string
	RequestHash string
	StatusCode  int
	Response    []byte
	Completed   bool
}

// NormalizeWorker ensures array fields encode as [] rather than null.
func NormalizeWorker(w *Worker) {
	if w.ChangedPaths == nil {
		w.ChangedPaths = []string{}
	}
	if w.TestEvidence == nil {
		w.TestEvidence = []string{}
	}
}
