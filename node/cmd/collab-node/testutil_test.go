package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/channel"
	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/relay"
	"collab/node/internal/store"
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
	return writeTestConfigRelay(t, dataDir, project, listen, keys, nil)
}

func writeTestConfigRelay(t *testing.T, dataDir, project, listen string, keys map[string]string, relayCfg *config.RelayConfig) config.NodeConfig {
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
		ProviderKeys: keys, Relay: relayCfg,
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

type pairingPayload struct {
	V         int    `json:"v"`
	NodeID    string `json:"nodeId"`
	Name      string `json:"name"`
	Key       string `json:"key"`
	Endpoints []struct {
		Type string `json:"type"`
		URL  string `json:"url"`
	} `json:"endpoints"`
	Code string `json:"code"`
}

func decodePairingPayload(t *testing.T, out store.PairingOutput) (pairingPayload, []byte) {
	t.Helper()
	var p pairingPayload
	if err := json.Unmarshal([]byte(out.Payload), &p); err != nil {
		t.Fatalf("decode pairing payload: %v", err)
	}
	key, err := base64.StdEncoding.DecodeString(p.Key)
	if err != nil || len(key) != 32 {
		t.Fatalf("pairing key: %v len=%d", err, len(key))
	}
	if p.Code != out.Code || p.V != 2 {
		t.Fatalf("pairing payload = %+v", p)
	}
	return p, key
}

type channelResult struct {
	status int
	body   []byte
}

func dialNode(t *testing.T, ctx context.Context, wsBase, nodeID string, key []byte) *channel.Client {
	t.Helper()
	client, err := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(0))
	if err != nil {
		t.Fatalf("channel dial %s: %v", wsBase, err)
	}
	t.Cleanup(func() { _ = client.Close() })
	return client
}

func waitChannelDial(t *testing.T, timeout time.Duration, wsBase, nodeID string, key []byte) *channel.Client {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	deadline := time.Now().Add(timeout)
	var lastErr error
	for time.Now().Before(deadline) {
		client, err := channel.Dial(ctx, wsBase, nodeID, key, channel.WithPingInterval(0))
		if err == nil {
			t.Cleanup(func() { _ = client.Close() })
			return client
		}
		lastErr = err
		time.Sleep(30 * time.Millisecond)
	}
	t.Fatalf("channel dial %s did not succeed: %v", wsBase, lastErr)
	return nil
}

func channelRequest(t *testing.T, ctx context.Context, client *channel.Client, method, path string, body any, token string) channelResult {
	t.Helper()
	var raw []byte
	if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
	}
	headers := map[string]string{}
	if body != nil {
		headers["Content-Type"] = "application/json"
	}
	if token != "" {
		headers["Authorization"] = "Bearer " + token
	}
	status, _, respBody, err := client.Do(ctx, channel.Request{Method: method, Path: path, Headers: headers, Body: raw})
	if err != nil {
		t.Fatalf("%s %s over channel: %v", method, path, err)
	}
	return channelResult{status: status, body: respBody}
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

func httpGETStatus(t *testing.T, url string) int {
	t.Helper()
	resp, err := (&http.Client{Timeout: 3 * time.Second}).Get(url)
	if err != nil {
		t.Fatalf("GET %s: %v", url, err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode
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

// startTestRelay runs the in-process relay library handler on a local port.
func startTestRelay(t *testing.T, secret []byte) (wsBase string) {
	t.Helper()
	rl, err := relay.New(relay.Config{Secret: secret})
	if err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewServer(rl)
	t.Cleanup(func() {
		rl.Close()
		ts.Close()
	})
	return "ws://" + strings.TrimPrefix(ts.URL, "http://")
}

func relaySecretB64() string {
	return base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{7}, 32))
}

func decodeRelaySecret(t *testing.T, raw string) []byte {
	t.Helper()
	b, err := base64.StdEncoding.DecodeString(raw)
	if err != nil || len(b) != 32 {
		t.Fatalf("relay secret: %v", err)
	}
	return b
}
