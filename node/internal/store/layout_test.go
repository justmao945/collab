package store

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestStoreRejectsSymlinkedTasksDirectoryWithoutTouchingTarget(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	if err := env.st.Close(); err != nil {
		t.Fatal(err)
	}
	tasksPath := filepath.Join(env.dir, "tasks")
	if err := os.RemoveAll(tasksPath); err != nil {
		t.Fatal(err)
	}
	external := filepath.Join(env.base, "external-tasks")
	if err := os.Mkdir(external, 0o700); err != nil {
		t.Fatal(err)
	}
	victimTemp := filepath.Join(external, ".tmp-victim")
	victimTask := filepath.Join(external, "victim.jsonl")
	for _, path := range []string{victimTemp, victimTask} {
		if err := os.WriteFile(path, []byte("untouched"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(external, tasksPath); err != nil {
		t.Fatal(err)
	}

	opened, err := Open(env.dir)
	if err == nil {
		_ = opened.Close()
		t.Fatal("symlinked tasks directory accepted")
	}
	if !strings.Contains(err.Error(), "tasks") || !strings.Contains(err.Error(), "real directory") {
		t.Fatalf("symlinked tasks err = %v", err)
	}
	for _, path := range []string{victimTemp, victimTask} {
		raw, err := os.ReadFile(path)
		if err != nil || string(raw) != "untouched" {
			t.Fatalf("external task target %s touched: content=%q err=%v", filepath.Base(path), raw, err)
		}
	}
}
