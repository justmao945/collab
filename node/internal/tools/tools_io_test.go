package tools

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestReadTimeoutListBoundsAndParentCancellation(t *testing.T) {
	limits := DefaultLimits()
	limits.CommandTimeout = 60 * time.Millisecond
	reg, root := newRegistry(t, limits)
	if err := os.WriteFile(filepath.Join(root, "data.txt"), []byte("hello\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	reg.testIOHook = func(ctx context.Context, operation string) {
		if operation == "read" {
			<-ctx.Done()
		}
	}
	start := time.Now()
	body, _ := runTool(t, reg, context.Background(), "read", map[string]any{"path": "data.txt"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "read tool timed out") || time.Since(start) > 2*time.Second {
		t.Fatalf("per-read timeout result = %v elapsed=%v", body, time.Since(start))
	}
	reg.testIOHook = nil
	body, _ = runTool(t, reg, context.Background(), "read", map[string]any{"path": "data.txt"})
	if body["ok"] != true || body["content"] != "hello\n" {
		t.Fatalf("read after timeout = %v", body)
	}

	// A parent cancellation must stay distinct from a per-call timeout, even
	// when it arrives in the middle of chunked file I/O.
	cancelReg, cancelRoot := newRegistry(t, DefaultLimits())
	big := strings.Repeat("x", 160<<10)
	if err := os.WriteFile(filepath.Join(cancelRoot, "big.txt"), []byte(big), 0o600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	var readCalls atomic.Int32
	cancelReg.testIOHook = func(ctx context.Context, operation string) {
		if operation == "read" && readCalls.Add(1) == 2 {
			cancel()
		}
	}
	body, _ = runTool(t, cancelReg, ctx, "read", map[string]any{"path": "big.txt"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "context canceled") ||
		strings.Contains(body["error"].(string), "timed out") || readCalls.Load() < 2 {
		t.Fatalf("mid-read parent cancel result = %v hookCalls=%d", body, readCalls.Load())
	}

	// List uses bounded chunk reads, keeps exact sorted truncation, and is
	// cancelable through the same context path.
	listLimits := DefaultLimits()
	listLimits.MaxDirectoryEntries = 3
	listReg, listRoot := newRegistry(t, listLimits)
	for _, name := range []string{"d", "b", "a", "c"} {
		if err := os.WriteFile(filepath.Join(listRoot, name), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	body, _ = runTool(t, listReg, context.Background(), "list", map[string]any{"path": "."})
	entries, _ := body["entries"].([]any)
	if body["ok"] != true || body["truncated"] != true || len(entries) != 3 {
		t.Fatalf("bounded list = %v", body)
	}
	var names []string
	for _, raw := range entries {
		names = append(names, raw.(map[string]any)["name"].(string))
	}
	if strings.Join(names, ",") != "a,b,c" {
		t.Fatalf("sorted bounded entries = %v", names)
	}

	listCtx, listCancel := context.WithCancel(context.Background())
	listStarted := make(chan struct{}, 1)
	listReg.testIOHook = func(ctx context.Context, operation string) {
		if operation == "list" {
			select {
			case listStarted <- struct{}{}:
			default:
			}
			<-ctx.Done()
		}
	}
	listDone := make(chan Outcome, 1)
	go func() {
		raw, _ := json.Marshal(map[string]any{"path": "."})
		listDone <- listReg.Run(listCtx, "list", raw)
	}()
	select {
	case <-listStarted:
	case <-time.After(2 * time.Second):
		t.Fatal("list I/O hook did not start")
	}
	listCancel()
	select {
	case out := <-listDone:
		var listed map[string]any
		if err := json.Unmarshal([]byte(out.Content), &listed); err != nil {
			t.Fatalf("cancelled list output: %q err=%v", out.Content, err)
		}
		if listed["ok"] != false || !strings.Contains(listed["error"].(string), "context canceled") {
			t.Fatalf("cancelled list = %v", listed)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("cancelled list did not return")
	}
}

func TestAtomicWriteSyncsParentDirectory(t *testing.T) {
	reg, root := newRegistry(t, DefaultLimits())
	var synced []string
	reg.testSyncDir = func(dir string) error {
		synced = append(synced, dir)
		return nil
	}
	body, _ := runTool(t, reg, context.Background(), "write", map[string]any{"path": "sub/a.txt", "content": "x"})
	if body["ok"] != true {
		t.Fatalf("write sub = %v", body)
	}
	body, _ = runTool(t, reg, context.Background(), "write", map[string]any{"path": "root.txt", "content": "y"})
	if body["ok"] != true {
		t.Fatalf("write root = %v", body)
	}
	if strings.Join(synced, ",") != "sub,." {
		t.Fatalf("synced directories = %v, want sub then .", synced)
	}
	reg.testSyncDir = func(string) error { return errors.New("directory fsync failed") }
	body, out := runTool(t, reg, context.Background(), "write", map[string]any{"path": "fail.txt", "content": "z"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "directory fsync failed") {
		t.Fatalf("write with failed parent fsync = %v", body)
	}
	if !out.UnknownMutation || out.InternalError == nil || len(out.ChangedPaths) != 0 {
		t.Fatalf("post-rename failure outcome = %+v, want unknown mutation with no committed effects", out)
	}
	// The rename already happened before directory fsync failed; callers must
	// treat the workspace mutation as unknown rather than retrying blindly.
	if got, err := os.ReadFile(filepath.Join(root, "fail.txt")); err != nil || string(got) != "z" {
		t.Fatalf("renamed file = %q err=%v, want z", got, err)
	}
}
