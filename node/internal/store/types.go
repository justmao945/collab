// Package store is the file-only persistence layer for one Node process. It
// has no SQL: config/devices are atomic JSON snapshots, each Worker is one
// authoritative JSONL file under tasks/, and diagnostics are daily JSONL logs.
package store

import (
	"errors"
	"os"
	"regexp"
	"sync"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

var (
	ErrNotFound        = errors.New("not found")
	ErrNotRunning      = errors.New("worker is not running")
	ErrContextState    = errors.New("worker context is inconsistent")
	ErrContextTooLarge = errors.New("worker context exceeds persisted size limit")
	ErrLimit           = errors.New("limit reached")
	ErrRequestConflict = errors.New("requestId conflict")
	ErrInvalidPairing  = errors.New("pairing code is invalid, expired, or already used")
	ErrAlreadyExists   = errors.New("already exists")
)

const (
	taskFileMode = 0o600
	dirMode      = 0o700
	nodeLockName = "node.lock"
	configName   = "config.json"
	devicesName  = "devices.json"
	pairingName  = "pairing.json"
	tasksDirName = "tasks"
	logsDirName  = "logs"
)

var safeIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`)

type idemEntry struct {
	rec      model.IdempotencyRecord
	workerID string
}

type pendingRequest struct {
	rec      model.IdempotencyRecord
	workerID string
}

type taskState struct {
	rec          model.WorkerRecord
	context      *model.WorkerContext
	contextBytes int // validated sum of marshaled context message sizes
	diagnostics  []model.WorkerToolCall
	steers       []model.WorkerSteer
	idempotency  []taskIdempotency
	seq          int64
	batches      int
	fileSize     int64
	path         string
}

// Store is the sole owner of Node runtime files. All mutations serialize
// through mu; reads use the same lock and in-memory indexes.
type Store struct {
	mu      sync.Mutex
	logMu   sync.Mutex
	dataDir string
	cfg     *config.NodeConfig
	lockF   *os.File
	failed  error

	tasks   map[string]*taskState
	idem    map[string]idemEntry
	pending map[string]pendingRequest

	devices         map[string]*model.Device
	deviceTokenHash map[string]string // token hash -> device id

	// testHook is an optional deterministic fault injector for store tests.
	testHook func(stage string) error
}

func nowUTC() string { return time.Now().UTC().Format(time.RFC3339Nano) }

func nowUTCAt(t time.Time) string { return t.UTC().Format(time.RFC3339Nano) }

func isTerminalStatus(status string) bool {
	switch status {
	case "idle", "failed", "interrupted", "cancelled":
		return true
	default:
		return false
	}
}

func isActiveStatus(status string) bool {
	return status == "queued" || status == "running"
}

func copyWorkerRecord(in model.WorkerRecord) model.WorkerRecord {
	out := in
	out.ChangedPaths = append([]string{}, in.ChangedPaths...)
	out.TestEvidence = append([]string{}, in.TestEvidence...)
	if in.Skills != nil {
		out.Skills = append([]model.SkillSnapshot{}, in.Skills...)
	}
	if in.MCP != nil {
		mcpSnap := *in.MCP
		out.MCP = &mcpSnap
	}
	if in.ToolStats != nil {
		out.ToolStats = append([]model.ToolStat{}, in.ToolStats...)
	}
	return out
}

func copyWorker(in model.Worker) model.Worker {
	out := in
	out.ChangedPaths = append([]string{}, in.ChangedPaths...)
	out.TestEvidence = append([]string{}, in.TestEvidence...)
	return out
}

func copyContext(in *model.WorkerContext) *model.WorkerContext {
	if in == nil {
		return nil
	}
	out := &model.WorkerContext{
		Messages:         append([]model.ContextMessage{}, in.Messages...),
		ToolCalls:        append([]model.WorkerToolCall{}, in.ToolCalls...),
		LastPromptTokens: in.LastPromptTokens,
		AwaitingModel:    in.AwaitingModel,
	}
	for i := range out.Messages {
		out.Messages[i].ToolCalls = append([]model.ContextToolCall{}, in.Messages[i].ToolCalls...)
	}
	return out
}

func copyTaskState(in *taskState) *taskState {
	if in == nil {
		return nil
	}
	out := &taskState{
		rec:          copyWorkerRecord(in.rec),
		context:      copyContext(in.context),
		contextBytes: in.contextBytes,
		diagnostics:  append([]model.WorkerToolCall{}, in.diagnostics...),
		steers:       append([]model.WorkerSteer{}, in.steers...),
		idempotency:  append([]taskIdempotency{}, in.idempotency...),
		seq:          in.seq,
		batches:      in.batches,
		fileSize:     in.fileSize,
		path:         in.path,
	}
	return out
}
