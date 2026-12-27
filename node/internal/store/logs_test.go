package store

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/node/internal/model"
)

func TestDailyLogsSharedRedactedRetentionAndNonAuthority(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	now := time.Now().UTC()
	env.st.AddLog("info", "node", "started safely")
	env.st.AddLog("error", "provider", "upstream failed api_key: super-secret-value bearer abcdef123456\nsecond line")
	todayPath := filepath.Join(env.dir, "logs", now.Format("2006-01-02")+".jsonl")
	info, err := os.Stat(todayPath)
	if err != nil {
		t.Fatalf("daily log missing: %v", err)
	}
	if info.Mode().Perm()&0o077 != 0 {
		t.Fatalf("log permissions too broad: %v", info.Mode().Perm())
	}
	raw, _ := os.ReadFile(todayPath)
	lines := strings.Split(strings.TrimSpace(string(raw)), "\n")
	if len(lines) != 2 {
		t.Fatalf("expected two shared daily log lines, got %d: %s", len(lines), raw)
	}
	if strings.Contains(string(raw), "super-secret-value") || strings.Contains(string(raw), "abcdef123456") {
		t.Fatalf("log leaked secret shape: %s", raw)
	}
	if strings.Contains(string(raw), "\nsecond line") {
		t.Fatalf("log did not normalize newlines: %q", raw)
	}
	var entry logLine
	if err := json.Unmarshal([]byte(lines[0]), &entry); err != nil || entry.Level != "info" || entry.Source != "node" {
		t.Fatalf("log line = %+v err=%v", entry, err)
	}

	// Retention keeps today plus previous 6 UTC dates; old/invalid names and
	// symlinks are not followed/removed.
	logsDir := filepath.Join(env.dir, "logs")
	oldName := now.AddDate(0, 0, -7).Format("2006-01-02") + ".jsonl"
	keepName := now.AddDate(0, 0, -6).Format("2006-01-02") + ".jsonl"
	for _, n := range []string{oldName, keepName} {
		if err := os.WriteFile(filepath.Join(logsDir, n), []byte("{}\n"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(logsDir, "notes.txt"), []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(env.base, "symlink-target")
	if err := os.WriteFile(target, []byte("target"), 0o600); err != nil {
		t.Fatal(err)
	}
	symlinkName := now.AddDate(0, 0, -8).Format("2006-01-02") + ".jsonl"
	if err := os.Symlink(target, filepath.Join(logsDir, symlinkName)); err != nil {
		t.Fatal(err)
	}
	env.st.cleanupLogs(now)
	if _, err := os.Stat(filepath.Join(logsDir, oldName)); !os.IsNotExist(err) {
		t.Fatalf("old log not removed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(logsDir, keepName)); err != nil {
		t.Fatalf("6-day log removed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(logsDir, "notes.txt")); err != nil {
		t.Fatalf("unrelated log file removed: %v", err)
	}
	if _, err := os.Stat(target); err != nil {
		t.Fatalf("symlink target affected: %v", err)
	}

	// Corrupt logs never affect authoritative startup/recovery.
	if err := os.WriteFile(todayPath, []byte("{torn\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	st := env.reopen()
	if _, err := st.GetWorker("missing"); err == nil {
		t.Fatal("unexpected worker")
	}
}

func TestDevicesStrictDecodeRejectsUnknownAndTrailing(t *testing.T) {
	for name, raw := range map[string][]byte{
		"unknown field": []byte(`{"version":1,"nodeId":"test-node-id","devices":[],"extra":true}`),
		"trailing data": []byte(`{"version":1,"nodeId":"test-node-id","devices":[]}{"extra":true}`),
	} {
		t.Run(name, func(t *testing.T) {
			env := newTestStoreEnv(t, nil)
			_ = env.st.Close()
			if err := os.WriteFile(filepath.Join(env.dir, "devices.json"), raw, 0o600); err != nil {
				t.Fatal(err)
			}
			st, err := Open(env.dir)
			if err == nil {
				_ = st.Close()
				t.Fatal("invalid devices.json accepted")
			}
			if !strings.Contains(err.Error(), "decode devices.json") {
				t.Fatalf("unexpected invalid devices err = %v", err)
			}
		})
	}
}

func TestDevicesNodeIdMismatchRejected(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	bad := devicesSnapshot{Version: 1, NodeID: "other-node", Devices: []model.Device{}}
	raw, _ := json.Marshal(bad)
	if err := os.WriteFile(filepath.Join(env.dir, "devices.json"), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	_ = env.st.Close()
	if _, err := Open(env.dir); err == nil || !strings.Contains(err.Error(), "nodeId") {
		t.Fatalf("nodeId mismatch err = %v", err)
	}
}
