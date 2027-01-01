package main

import (
	"context"
	"errors"
	"net"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

type bindFailureStreamer struct {
	entered    chan struct{}
	exited     chan struct{}
	exitedOnce sync.Once
	active     int32
}

func (s *bindFailureStreamer) Stream(ctx context.Context, req provider.Request, onOutput func()) (provider.Result, error) {
	atomic.AddInt32(&s.active, 1)
	defer atomic.AddInt32(&s.active, -1)
	select {
	case s.entered <- struct{}{}:
	default:
	}
	<-ctx.Done()
	s.exitedOnce.Do(func() { close(s.exited) })
	return provider.Result{}, ctx.Err()
}

func TestServeBindFailureShutsDownRecoveredWorkerBeforeStoreClose(t *testing.T) {
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	writeTestConfigFile(t, dataDir, project, "127.0.0.1:7443", nil)
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w-bind-failure", ProjectID: "demo", ProfileID: "good", ProfileRevision: 2,
			Name: "bind failure worker", Title: "Bind failure task", ModelAlias: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash",
			Effort: "high", Brief: "recovery must not outlive failed serve", Status: "queued",
			CreatedAt: now, UpdatedAt: now, ChangedPaths: []string{}, TestEvidence: []string{},
		},
		ProjectName: "project", ProjectRoot: project, ProfileName: "Good Worker",
		ProfilePrompt: "test prompt", SessionID: "session-bind", Provider: "opencode-go",
		ModelID: "deepseek-v4.1-flash",
	}
	if err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}

	streamer := &bindFailureStreamer{entered: make(chan struct{}, 1), exited: make(chan struct{})}
	oldStreamer, oldListen := serveStreamer, listenTCP
	serveStreamer = func() provider.Streamer { return streamer }
	listenTCP = func(network, address string) (net.Listener, error) {
		select {
		case <-streamer.entered:
		case <-time.After(5 * time.Second):
			return nil, errors.New("worker did not start before bind failure")
		}
		return nil, errors.New("injected bind failure")
	}
	defer func() {
		serveStreamer = oldStreamer
		listenTCP = oldListen
	}()

	err = serve(dataDir)
	if err == nil || !strings.Contains(err.Error(), "injected bind failure") {
		t.Fatalf("serve bind failure err = %v", err)
	}
	if active := atomic.LoadInt32(&streamer.active); active != 0 {
		t.Fatalf("worker goroutine still active after serve returned: %d", active)
	}
	select {
	case <-streamer.exited:
	default:
		t.Fatal("worker stream did not exit before serve returned")
	}
	reopened, err := store.Open(dataDir)
	if err != nil {
		t.Fatalf("store lock/state unavailable after bind failure shutdown: %v", err)
	}
	_ = reopened.Close()
}
