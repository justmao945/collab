package model

import "encoding/json"

// Projects returned to devices omit host paths.
type Project struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	AllowWrite bool   `json:"allowWrite"`
}

type ProjectDetail struct {
	ID               string `json:"id"`
	Name             string `json:"name"`
	Root             string `json:"root"`
	AllowWrite       bool   `json:"allowWrite"`
	MaxWorkers       int    `json:"maxWorkers"`
	DefaultProfileID string `json:"defaultProfileId"`
	ActiveWorkers    int    `json:"activeWorkers"`
}

type CatalogModel struct {
	Alias         string   `json:"alias"`
	Name          string   `json:"name"`
	Provider      string   `json:"provider"`
	ModelID       string   `json:"modelId"`
	Efforts       []string `json:"efforts"`
	DefaultEffort string   `json:"defaultEffort"`
}

type AdminModel struct {
	CatalogModel
	MaxToolPolicy string `json:"maxToolPolicy"`
}

type Profile struct {
	ID               string `json:"id"`
	Slug             string `json:"slug"`
	Name             string `json:"name"`
	IntendedUse      string `json:"intendedUse"`
	Prompt           string `json:"prompt"`
	ModelAlias       string `json:"modelAlias"`
	Effort           string `json:"effort"`
	ToolPolicy       string `json:"toolPolicy"`
	DefaultProjectID string `json:"defaultProjectId"`
	Revision         int    `json:"revision"`
	Archived         bool   `json:"archived"`
}

// Worker is the public worker/task snapshot returned by device and admin APIs.
type Worker struct {
	ID              string   `json:"id"`
	ProjectID       string   `json:"projectId"`
	ProfileID       string   `json:"profileId"`
	ProfileRevision int      `json:"profileRevision"`
	Name            string   `json:"name"`
	ModelAlias      string   `json:"modelAlias"`
	ModelName       string   `json:"modelName"`
	Effort          string   `json:"effort"`
	ToolPolicy      string   `json:"toolPolicy"`
	Brief           string   `json:"brief"`
	Status          string   `json:"status"`
	CurrentActivity string   `json:"currentActivity"`
	Turn            int      `json:"turn"`
	CreatedAt       string   `json:"createdAt"`
	UpdatedAt       string   `json:"updatedAt"`
	Result          string   `json:"result"`
	Error           string   `json:"error"`
	ChangedPaths    []string `json:"changedPaths"`
	TestEvidence    []string `json:"testEvidence"`
}

// WorkerRecord includes server-only fields that must never be exposed to devices.
type WorkerRecord struct {
	Worker
	ProfilePrompt string
	SessionID     string
	SessionDir    string
	Provider      string
	ModelID       string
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
	Projects []Project      `json:"projects"`
	Models   []CatalogModel `json:"models"`
	Profiles []Profile      `json:"profiles"`
	Workers  []Worker       `json:"workers"`
	Epoch    string         `json:"epoch"`
	HeadSeq  int64          `json:"headSeq"`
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
