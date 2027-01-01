package store

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"

	"collab/node/internal/model"
)

const (
	taskEnvelopeVersion = 1
	taskSnapshotVersion = 1
	maxTaskLineBytes    = 64 << 20
	compactBatchLimit   = 64
	compactBytesMin     = 1 << 20
)

type taskIdempotency struct {
	RequestID   string `json:"requestId"`
	Action      string `json:"action"`
	RequestHash string `json:"requestHash"`
	StatusCode  int    `json:"statusCode"`
	Response    string `json:"response"`
	CreatedAt   string `json:"createdAt"`
}

type taskSnapshot struct {
	Version     int                    `json:"version"`
	Timestamp   string                 `json:"timestamp"`
	Worker      model.WorkerRecord     `json:"worker"`
	Context     *model.WorkerContext   `json:"context,omitempty"`
	Diagnostics []model.WorkerToolCall `json:"diagnostics,omitempty"`
	Steers      []model.WorkerSteer    `json:"steers,omitempty"`
	Idempotency []taskIdempotency      `json:"idempotency,omitempty"`
}

type taskEnvelope struct {
	Version   int             `json:"v"`
	Kind      string          `json:"kind"`
	Seq       int64           `json:"seq"`
	Timestamp string          `json:"timestamp"`
	SHA256    string          `json:"sha256"`
	Payload   json.RawMessage `json:"payload"`
}

type taskBatch struct {
	Ops []taskOp `json:"ops"`
}

type contextHeader struct {
	AwaitingModel    bool `json:"awaitingModel"`
	LastPromptTokens int  `json:"lastPromptTokens"`
}

type taskOp struct {
	Op          string                  `json:"op"`
	Worker      *model.WorkerRecord     `json:"worker,omitempty"`
	Context     *model.WorkerContext    `json:"context,omitempty"`
	Header      *contextHeader          `json:"header,omitempty"`
	Messages    *[]model.ContextMessage `json:"messages,omitempty"`
	ToolCalls   *[]model.WorkerToolCall `json:"toolCalls,omitempty"`
	Diagnostics *[]model.WorkerToolCall `json:"diagnostics,omitempty"`
	Steers      *[]model.WorkerSteer    `json:"steers,omitempty"`
	Idempotency *taskIdempotency        `json:"idempotency,omitempty"`
}

func strictDecode(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	var extra any
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("trailing JSON data")
		}
		return err
	}
	return nil
}

func taskSnapshotFromState(st *taskState, ts string) taskSnapshot {
	snap := taskSnapshot{
		Version:     taskSnapshotVersion,
		Timestamp:   ts,
		Worker:      copyWorkerRecord(st.rec),
		Diagnostics: append([]model.WorkerToolCall{}, st.diagnostics...),
		Steers:      append([]model.WorkerSteer{}, st.steers...),
		Idempotency: append([]taskIdempotency{}, st.idempotency...),
	}
	if st.context != nil {
		snap.Context = copyContext(st.context)
	}
	return snap
}

func marshalTaskEnvelope(kind string, seq int64, ts string, payload any) ([]byte, error) {
	rawPayload, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(rawPayload)
	env := taskEnvelope{
		Version: taskEnvelopeVersion, Kind: kind, Seq: seq, Timestamp: ts,
		SHA256: hex.EncodeToString(sum[:]), Payload: rawPayload,
	}
	line, err := json.Marshal(env)
	if err != nil {
		return nil, err
	}
	return append(line, '\n'), nil
}

func marshalSnapshotLine(st *taskState, ts string) ([]byte, error) {
	return marshalTaskEnvelope("snapshot", st.seq, ts, taskSnapshotFromState(st, ts))
}

func marshalBatchLine(st *taskState, ops []taskOp, ts string) ([]byte, error) {
	return marshalTaskEnvelope("batch", st.seq, ts, taskBatch{Ops: ops})
}

func taskStateFromSnapshot(snap taskSnapshot, path string, seq int64) (*taskState, error) {
	if snap.Version != taskSnapshotVersion {
		return nil, fmt.Errorf("unsupported task snapshot version %d", snap.Version)
	}
	rec := copyWorkerRecord(snap.Worker)
	if !safeIDPattern.MatchString(rec.ID) {
		return nil, fmt.Errorf("invalid worker id %q", rec.ID)
	}
	if !validWorkerStatus(rec.Status) {
		return nil, fmt.Errorf("invalid worker status %q", rec.Status)
	}
	if !model.ValidWorkerTitle(rec.Title) {
		return nil, fmt.Errorf("invalid worker title %q", rec.Title)
	}
	model.NormalizeWorker(&rec.Worker)
	st := &taskState{
		rec: rec, context: copyContext(snap.Context),
		diagnostics: append([]model.WorkerToolCall{}, snap.Diagnostics...),
		steers:      append([]model.WorkerSteer{}, snap.Steers...),
		idempotency: append([]taskIdempotency{}, snap.Idempotency...),
		seq:         seq, path: path,
	}
	if st.context != nil {
		size, err := contextMessagesBytes(st.context.Messages)
		if err != nil {
			return nil, err
		}
		st.contextBytes = size
	}
	if err := validateTaskIdempotency(st.idempotency); err != nil {
		return nil, err
	}
	return st, nil
}

func validWorkerStatus(status string) bool {
	switch status {
	case "queued", "running", "idle", "failed", "interrupted", "cancelled":
		return true
	default:
		return false
	}
}

func contextMessagesBytes(messages []model.ContextMessage) (int, error) {
	total := 0
	for _, m := range messages {
		raw, err := json.Marshal(m)
		if err != nil {
			return 0, err
		}
		total += len(raw)
		if total > model.MaxPersistedWorkerContextBytes {
			return 0, ErrContextTooLarge
		}
	}
	return total, nil
}

func validateTaskIdempotency(list []taskIdempotency) error {
	seen := map[string]bool{}
	for _, it := range list {
		if it.RequestID == "" || it.Action == "" || it.RequestHash == "" || it.StatusCode <= 0 || it.Response == "" {
			return errors.New("invalid task idempotency record")
		}
		if !json.Valid([]byte(it.Response)) {
			return errors.New("task idempotency response is not valid JSON")
		}
		if seen[it.RequestID] {
			return fmt.Errorf("duplicate requestId %q in task idempotency", it.RequestID)
		}
		seen[it.RequestID] = true
	}
	return nil
}

func applyTaskOps(st *taskState, ops []taskOp) error {
	if len(ops) == 0 {
		return errors.New("empty task batch")
	}
	for _, op := range ops {
		switch op.Op {
		case "worker.put":
			if op.Worker == nil || op.Worker.ID != st.rec.ID || !validWorkerStatus(op.Worker.Status) || !model.ValidWorkerTitle(op.Worker.Title) {
				return errors.New("invalid worker.put op")
			}
			rec := copyWorkerRecord(*op.Worker)
			model.NormalizeWorker(&rec.Worker)
			st.rec = rec
		case "context.put":
			if op.Context == nil {
				return errors.New("invalid context.put op")
			}
			size, err := contextMessagesBytes(op.Context.Messages)
			if err != nil {
				return err
			}
			st.context = copyContext(op.Context)
			st.contextBytes = size
		case "context.header":
			if st.context == nil || op.Header == nil {
				return errors.New("context.header requires context")
			}
			st.context.AwaitingModel = op.Header.AwaitingModel
			if op.Header.LastPromptTokens < 0 {
				return errors.New("negative lastPromptTokens")
			}
			st.context.LastPromptTokens = op.Header.LastPromptTokens
		case "context.messages_append":
			if st.context == nil || op.Messages == nil {
				return errors.New("messages append requires context")
			}
			added, err := contextMessagesBytes(*op.Messages)
			if err != nil {
				return err
			}
			if st.contextBytes+added > model.MaxPersistedWorkerContextBytes {
				return ErrContextTooLarge
			}
			st.context.Messages = append(st.context.Messages, (*op.Messages)...)
			st.contextBytes += added
		case "context.messages_replace":
			if st.context == nil || op.Messages == nil {
				return errors.New("messages replace requires context")
			}
			size, err := contextMessagesBytes(*op.Messages)
			if err != nil {
				return err
			}
			st.context.Messages = append([]model.ContextMessage{}, (*op.Messages)...)
			st.contextBytes = size
		case "context.delete":
			st.context = nil
			st.contextBytes = 0
		case "tool_calls.put":
			if st.context == nil || op.ToolCalls == nil {
				return errors.New("tool_calls.put requires context")
			}
			st.context.ToolCalls = append([]model.WorkerToolCall{}, (*op.ToolCalls)...)
		case "diagnostics.put":
			if op.Diagnostics == nil {
				return errors.New("diagnostics.put requires array")
			}
			st.diagnostics = append([]model.WorkerToolCall{}, (*op.Diagnostics)...)
		case "steers.put":
			if op.Steers == nil {
				return errors.New("steers.put requires array")
			}
			st.steers = append([]model.WorkerSteer{}, (*op.Steers)...)
		case "idempotency.put":
			if op.Idempotency == nil {
				return errors.New("idempotency.put requires record")
			}
			if err := validateTaskIdempotency([]taskIdempotency{*op.Idempotency}); err != nil {
				return err
			}
			for _, existing := range st.idempotency {
				if existing.RequestID == op.Idempotency.RequestID {
					return errors.New("duplicate idempotency.put requestId")
				}
			}
			st.idempotency = append(st.idempotency, *op.Idempotency)
		default:
			return fmt.Errorf("unknown task op %q", op.Op)
		}
	}
	return nil
}

// validateTaskEnvelope parses and checks one complete line without its newline.
func validateTaskEnvelope(line []byte) (taskEnvelope, error) {
	var env taskEnvelope
	if err := strictDecode(line, &env); err != nil {
		return env, fmt.Errorf("decode envelope: %w", err)
	}
	if env.Version != taskEnvelopeVersion {
		return env, fmt.Errorf("unsupported task envelope version %d", env.Version)
	}
	if env.Kind != "snapshot" && env.Kind != "batch" {
		return env, fmt.Errorf("unsupported task record kind %q", env.Kind)
	}
	if env.Seq < 1 || env.Timestamp == "" {
		return env, errors.New("invalid task sequence/timestamp")
	}
	if len(env.Payload) == 0 {
		return env, errors.New("empty task payload")
	}
	sum := sha256.Sum256(env.Payload)
	if !subtleHexEqual(hex.EncodeToString(sum[:]), env.SHA256) {
		return env, errors.New("task record checksum mismatch")
	}
	return env, nil
}

func subtleHexEqual(a, b string) bool {
	if len(a) != len(b) {
		return false
	}
	var v byte
	for i := 0; i < len(a); i++ {
		v |= a[i] ^ b[i]
	}
	return v == 0
}

// loadTaskFile replays snapshot + strictly sequential batches. Only a final
// unterminated torn append is truncated; any newline-terminated invalid record
// or sequence gap fails closed.
