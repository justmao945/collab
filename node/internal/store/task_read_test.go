package store

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"
)

type partialFailReader struct {
	data []byte
	err  error
}

func (r *partialFailReader) Read(p []byte) (int, error) {
	if len(r.data) > 0 {
		n := copy(p, r.data)
		r.data = r.data[n:]
		return n, nil
	}
	return 0, r.err
}

func TestTaskFileReadErrorIsNeverTruncatedAsTornTail(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	env.createWorker("w-readerr", "queued", "read failure")
	path := filepath.Join(env.dir, "tasks", "w-readerr.jsonl")
	committed, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	partial := append(append([]byte{}, committed...), []byte(`{"v":1,"kind":"batch"`)...)
	if err := os.WriteFile(path, partial, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}

	injected := errors.New("injected task read failure")
	original := taskFileReader
	taskFileReader = func(*os.File) io.Reader {
		return &partialFailReader{data: append([]byte(nil), partial...), err: injected}
	}
	defer func() { taskFileReader = original }()

	if _, err := Open(env.dir); err == nil || !errors.Is(err, injected) {
		t.Fatalf("partial non-EOF read err = %v, want injected error", err)
	}
	after, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(after) != string(partial) {
		t.Fatalf("task file was modified despite read error: got %d bytes want %d", len(after), len(partial))
	}

	// Normal EOF still treats the final unterminated bytes as a torn tail.
	taskFileReader = original
	reopened, err := Open(env.dir)
	if err != nil {
		t.Fatalf("normal torn-tail reopen after restoring reader: %v", err)
	}
	if _, err := reopened.GetWorker("w-readerr"); err != nil {
		t.Fatalf("committed prefix lost after normal reopen: %v", err)
	}
	_ = reopened.Close()
}
