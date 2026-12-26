package control

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func startTestServer(t *testing.T, dataDir string, count *atomic.Int32) (*Server, chan error) {
	t.Helper()
	srv, err := Listen(dataDir, func() (Pairing, error) {
		n := count.Add(1)
		return Pairing{
			Code:      fmt.Sprintf("code-%d", n),
			ExpiresAt: time.Now().Add(5 * time.Minute),
			Payload:   fmt.Sprintf(`{"v":1,"origin":"http://192.168.1.20:7443","code":"code-%d","name":"test node"}`, n),
			QR:        fmt.Sprintf("QR-%d", n),
		}, nil
	})
	if err != nil {
		t.Fatalf("Listen: %v", err)
	}
	errCh := make(chan error, 1)
	go func() {
		errCh <- srv.Serve()
	}()
	return srv, errCh
}

func stopTestServer(t *testing.T, srv *Server, errCh chan error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if err := srv.Shutdown(ctx); err != nil {
		t.Fatalf("Shutdown: %v", err)
	}
	select {
	case err := <-errCh:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			t.Fatalf("Serve: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Serve did not return after Shutdown")
	}
}

func TestSocketPermissionsLiveNodeAndCleanShutdown(t *testing.T) {
	dataDir := t.TempDir()
	if err := os.Chmod(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	path := SocketPath(dataDir)
	if filepath.Base(path) != SocketFileName || filepath.Dir(path) != dataDir {
		t.Fatalf("SocketPath(%q) = %q", dataDir, path)
	}

	var count atomic.Int32
	srv, errCh := startTestServer(t, dataDir, &count)
	info, err := os.Lstat(path)
	if err != nil {
		t.Fatalf("lstat socket: %v", err)
	}
	if info.Mode()&os.ModeSocket == 0 {
		t.Fatalf("control path mode = %v, want socket", info.Mode())
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("control socket permissions = %o, want 0600", info.Mode().Perm())
	}

	client := NewClient(dataDir)
	first, err := client.CreatePairing(context.Background())
	if err != nil {
		t.Fatalf("first CreatePairing: %v", err)
	}
	second, err := client.CreatePairing(context.Background())
	if err != nil {
		t.Fatalf("second CreatePairing: %v", err)
	}
	if first.Code == "" || first.Code == second.Code || first.QR == "" || first.QR == second.QR || first.Payload == second.Payload {
		t.Fatalf("pairing responses were not fresh: first=%+v second=%+v", first, second)
	}

	if _, err := Listen(dataDir, func() (Pairing, error) { return Pairing{}, nil }); err == nil ||
		!strings.Contains(err.Error(), "already listening") {
		t.Fatalf("second Listen over live Node err = %v, want already listening", err)
	}
	if _, err := client.CreatePairing(context.Background()); err != nil {
		t.Fatalf("live server stopped responding after refused second Listen: %v", err)
	}
	if _, err := os.Lstat(path); err != nil {
		t.Fatalf("live socket was removed by refused second Listen: %v", err)
	}

	stopTestServer(t, srv, errCh)
	if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("socket still exists after graceful shutdown: %v", err)
	}
	if _, err := client.CreatePairing(context.Background()); err == nil ||
		!strings.Contains(err.Error(), "not running") || !strings.Contains(err.Error(), "collab-node serve") {
		t.Fatalf("client after shutdown err = %v, want actionable not-running error", err)
	}
}

func TestStaleSocketReplacedAndNonSocketPreserved(t *testing.T) {
	dataDir := t.TempDir()
	path := SocketPath(dataDir)

	// Leave a stale socket behind as a crashed Node would.
	staleLn, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	staleLn.SetUnlinkOnClose(false)
	if err := staleLn.Close(); err != nil {
		t.Fatal(err)
	}
	staleInfo, err := os.Lstat(path)
	if err != nil || staleInfo.Mode()&os.ModeSocket == 0 {
		t.Fatalf("stale socket setup: info=%v err=%v", staleInfo, err)
	}
	if _, err := NewClient(dataDir).CreatePairing(context.Background()); err == nil ||
		!strings.Contains(err.Error(), "stale") || !strings.Contains(err.Error(), "collab-node serve") {
		t.Fatalf("client over stale socket err = %v, want stale not-running error", err)
	}

	var count atomic.Int32
	srv, errCh := startTestServer(t, dataDir, &count)
	info, err := os.Lstat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("replaced stale socket mode=%v perm=%o", info.Mode(), info.Mode().Perm())
	}
	if pairing, err := NewClient(dataDir).CreatePairing(context.Background()); err != nil || pairing.QR == "" {
		t.Fatalf("CreatePairing after stale replacement = %+v, %v", pairing, err)
	}
	stopTestServer(t, srv, errCh)
	if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("socket still exists after shutdown: %v", err)
	}

	const original = "do not delete this regular file"
	if err := os.WriteFile(path, []byte(original), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Listen(dataDir, func() (Pairing, error) { return Pairing{}, nil }); err == nil ||
		!strings.Contains(err.Error(), "not a socket") || !strings.Contains(err.Error(), "refusing to remove") {
		t.Fatalf("Listen over regular file err = %v, want refusal", err)
	}
	raw, err := os.ReadFile(path)
	if err != nil || string(raw) != original {
		t.Fatalf("regular file changed after refused Listen: %q err=%v", raw, err)
	}

	// A same-user replacement file at the socket path must also survive shutdown.
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	srv2, errCh2 := startTestServer(t, dataDir, &count)
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	const replacement = "replacement file"
	if err := os.WriteFile(path, []byte(replacement), 0o600); err != nil {
		t.Fatal(err)
	}
	stopTestServer(t, srv2, errCh2)
	raw, err = os.ReadFile(path)
	if err != nil || string(raw) != replacement {
		t.Fatalf("replacement file after shutdown = %q err=%v", raw, err)
	}
}

func TestClientTimesOutOnUnresponsiveControlSocket(t *testing.T) {
	dataDir := t.TempDir()
	path := SocketPath(dataDir)
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	release := make(chan struct{})
	defer close(release)
	go func() {
		conn, err := ln.AcceptUnix()
		if err != nil {
			return
		}
		defer conn.Close()
		<-release
	}()

	client := &Client{DataDir: dataDir, Timeout: 100 * time.Millisecond}
	if _, err := client.CreatePairing(context.Background()); err == nil || !strings.Contains(err.Error(), "timed out") {
		t.Fatalf("CreatePairing on unresponsive socket err = %v, want timeout", err)
	}
}
