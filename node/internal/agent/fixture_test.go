package agent

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/store"
)

type fixtureEnvelope struct {
	Version   int             `json:"v"`
	Kind      string          `json:"kind"`
	Seq       int64           `json:"seq"`
	Timestamp string          `json:"timestamp"`
	SHA256    string          `json:"sha256"`
	Payload   json.RawMessage `json:"payload"`
}

type fixtureSnapshot struct {
	Version   int                  `json:"version"`
	Timestamp string               `json:"timestamp"`
	Worker    model.WorkerRecord   `json:"worker"`
	Context   *model.WorkerContext `json:"context,omitempty"`
}

// reopenWithFixture rewrites env.id's task JSONL as an old-format running
// snapshot and reopens the store so recovery loads it from disk.
func reopenWithFixture(t *testing.T, env *agentEnv, rec model.WorkerRecord, wc *model.WorkerContext) {
	t.Helper()
	dataDir := env.st.CanonicalDataDir()
	env.sup.Shutdown()
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}
	ts := time.Now().UTC().Format(time.RFC3339Nano)
	payload, err := json.Marshal(fixtureSnapshot{
		Version: 1, Timestamp: ts, Worker: rec, Context: wc,
	})
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(payload)
	line, err := json.Marshal(fixtureEnvelope{
		Version: 1, Kind: "snapshot", Seq: 1, Timestamp: ts,
		SHA256: hex.EncodeToString(sum[:]), Payload: payload,
	})
	if err != nil {
		t.Fatal(err)
	}
	line = append(line, '\n')
	path := filepath.Join(dataDir, "tasks", rec.ID+".jsonl")
	if err := os.WriteFile(path, line, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(path, 0o600); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	env.st = st
	t.Cleanup(func() { _ = st.Close() })
}
