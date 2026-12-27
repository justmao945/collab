package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
)

func buildTestBinaries(t *testing.T) string {
	t.Helper()
	nodeBin := filepath.Join(t.TempDir(), "collab-node")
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

func writeTestProject(t *testing.T, base string) string {
	t.Helper()
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(project, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return project
}

func writeTestConfigFile(t *testing.T, dataDir, project, listen string, keys map[string]string) config.NodeConfig {
	t.Helper()
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if keys == nil {
		keys = map[string]string{"opencode-go": "fake-opencode-key", "kimi-code": "fake-kimi-key"}
	}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: idgen.UUID(), NodeName: "binary test node",
		Listen: listen, Projects: []config.ProjectConfig{{ID: "demo", Root: project}},
		ProviderKeys: keys,
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	raw, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	return cfg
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

func startNodeProcess(t *testing.T, nodeBin string, args ...string) (*exec.Cmd, *lockedBuffer, chan error) {
	t.Helper()
	logs := &lockedBuffer{}
	cmd := exec.Command(nodeBin, args...)
	cmd.Stdout = logs
	cmd.Stderr = logs
	if err := cmd.Start(); err != nil {
		t.Fatalf("start node: %v", err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	return cmd, logs, waitCh
}

type httpResult struct {
	status int
	body   []byte
}

func httpRequest(t *testing.T, method, url string, body any, token string) httpResult {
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
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := (&http.Client{Timeout: 10 * time.Second}).Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", method, url, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return httpResult{status: resp.StatusCode, body: raw}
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
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("node did not become ready at %s", url)
}

func runNodeCLI(t *testing.T, nodeBin string, args ...string) (string, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, nodeBin, args...).CombinedOutput()
	return string(out), err
}

func decodeJSON[T any](t *testing.T, raw []byte) T {
	t.Helper()
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode %s: %v", raw, err)
	}
	return out
}

func freePortError(host string, port int) error {
	ln, err := net.Listen("tcp", net.JoinHostPort(host, strconv.Itoa(port)))
	if err != nil {
		return err
	}
	return ln.Close()
}
