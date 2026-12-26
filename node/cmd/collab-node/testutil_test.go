package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/store"
)

func buildTestBinaries(t *testing.T) string {
	t.Helper()
	base := t.TempDir()
	nodeBin := filepath.Join(base, "collab-node")
	// The test build tag injects the deterministic fake provider compile-time.
	// Production builds never include that file or streamer.
	if out, err := exec.Command("go", "build", "-tags", "collabtestprovider", "-o", nodeBin, ".").CombinedOutput(); err != nil {
		t.Fatalf("build collab-node: %v\n%s", err, out)
	}
	return nodeBin
}

func freeTCPPort(t *testing.T, host string) int {
	t.Helper()
	ln, err := net.Listen("tcp", net.JoinHostPort(host, "0"))
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	return port
}

type httpResult struct {
	status  int
	headers http.Header
	body    []byte
}

func httpRequest(t *testing.T, method, url string, body any, headers map[string]string) httpResult {
	t.Helper()
	var reader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequest(method, url, reader)
	if err != nil {
		t.Fatal(err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	client := &http.Client{Timeout: 10 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", method, url, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return httpResult{status: resp.StatusCode, headers: resp.Header, body: raw}
}

func waitHTTPReady(t *testing.T, url string, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	client := &http.Client{Timeout: 2 * time.Second}
	for time.Now().Before(deadline) {
		resp, err := client.Get(url)
		if err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == 200 {
				return
			}
		}
		time.Sleep(75 * time.Millisecond)
	}
	t.Fatalf("node did not become ready at %s", url)
}

func authHeaders(token string) map[string]string {
	return map[string]string{"Authorization": "Bearer " + token}
}

// seedPairedDevice writes one active device token hash before the binary
// starts, so binary smoke tests can exercise authenticated /v1 routes without
// needing to decode a pairing QR code.
func seedPairedDevice(t *testing.T, dataDir, name, token string) {
	t.Helper()
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	limits := config.DefaultLimits()
	st, err := store.Open(dataDir, limits.EventRetention, limits.LogRetention, limits.MaxProfiles, limits.MaxDevices)
	if err != nil {
		t.Fatalf("open store to seed device: %v", err)
	}
	sum := sha256.Sum256([]byte(token))
	if _, err := st.CreateDevice(name, hex.EncodeToString(sum[:])); err != nil {
		_ = st.Close()
		t.Fatalf("seed paired device: %v", err)
	}
	if err := st.Close(); err != nil {
		t.Fatalf("close seeded store: %v", err)
	}
}

type lockedBuffer struct {
	mu  sync.Mutex
	buf strings.Builder
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func waitForOutput(t *testing.T, out *lockedBuffer, substr string, timeout time.Duration) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if strings.Contains(out.String(), substr) {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("node output missing %q:\n%s", substr, out.String())
}

func decodeBody[T any](t *testing.T, raw []byte) T {
	t.Helper()
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode body %s: %v", raw, err)
	}
	return out
}

func runNodeCLI(t *testing.T, nodeBin string, args ...string) string {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, nodeBin, args...).CombinedOutput()
	if err != nil {
		t.Fatalf("collab-node %s: %v\n%s", strings.Join(args, " "), err, out)
	}
	return string(out)
}

func freePortError(t *testing.T, host string, port int) error {
	t.Helper()
	ln, err := net.Listen("tcp", net.JoinHostPort(host, fmt.Sprintf("%d", port)))
	if err != nil {
		return err
	}
	return ln.Close()
}

func writeTestProject(t *testing.T, base string) string {
	t.Helper()
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(project, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n\nfunc main() {}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return project
}
