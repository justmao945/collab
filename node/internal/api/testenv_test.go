package api

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/fakeprovider"
	"collab/node/internal/idgen"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

type apiEnv struct {
	t        *testing.T
	base     string
	dataDir  string
	project  string
	cfg      config.NodeConfig
	st       *store.Store
	node     *Node
	ts       *httptest.Server
	client   *http.Client
	token    string
	deviceID string
}

func writeAPIConfig(t *testing.T, base, dataDir, project string, keys map[string]string, projects []config.ProjectConfig, listen string) config.NodeConfig {
	return writeAPIConfigWithOmp(t, base, dataDir, project, keys, projects, listen, nil)
}

func writeAPIConfigWithOmp(t *testing.T, base, dataDir, project string, keys map[string]string, projects []config.ProjectConfig, listen string, omp *config.OmpConfig) config.NodeConfig {
	t.Helper()
	return writeAPIConfigWithCatalog(t, base, dataDir, project, keys, projects, listen, omp, nil)
}

func writeAPIConfigWithCatalog(t *testing.T, base, dataDir, project string, keys map[string]string, projects []config.ProjectConfig, listen string, omp *config.OmpConfig, agents *config.AgentsConfig) config.NodeConfig {
	t.Helper()
	if keys == nil {
		keys = map[string]string{"opencode-go": "fake-opencode-secret-key", "kimi-code": "fake-kimi-secret-key"}
	}
	if omp == nil {
		fakePath := filepath.Join(base, "fake-omp")
		if err := os.WriteFile(fakePath, []byte("#!/bin/sh\nexit 0\n"), 0o700); err != nil {
			t.Fatal(err)
		}
		omp = &config.OmpConfig{Path: fakePath}
	}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: idgen.UUID(), NodeName: "test node",
		Listen: listen, Projects: projects, ProviderKeys: keys, Agents: agents, Omp: omp,
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatalf("validate test config: %v", err)
	}
	raw, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	return cfg
}

func newAPIEnv(t *testing.T) *apiEnv {
	return newAPIEnvWithStreamer(t, nil, fakeprovider.New())
}

func newAPIEnvWithKeys(t *testing.T, keys map[string]string) *apiEnv {
	return newAPIEnvWithStreamer(t, keys, fakeprovider.New())
}

func newAPIEnvWithStreamer(t *testing.T, keys map[string]string, streamer provider.Streamer) *apiEnv {
	return newAPIEnvWithStreamerAndOmp(t, keys, streamer, nil)
}

func newAPIEnvWithOmp(t *testing.T, keys map[string]string, omp *config.OmpConfig) *apiEnv {
	return newAPIEnvWithStreamerAndOmp(t, keys, fakeprovider.New(), omp)
}

func newAPIEnvWithAgents(t *testing.T, keys map[string]string, agents *config.AgentsConfig) *apiEnv {
	return newAPIEnvWithStreamerAndCatalog(t, keys, fakeprovider.New(), nil, agents)
}

func newAPIEnvWithOmpAndAgents(t *testing.T, keys map[string]string, omp *config.OmpConfig, agents *config.AgentsConfig) *apiEnv {
	return newAPIEnvWithStreamerAndCatalog(t, keys, fakeprovider.New(), omp, agents)
}

func newAPIEnvWithStreamerAndOmp(t *testing.T, keys map[string]string, streamer provider.Streamer, omp *config.OmpConfig) *apiEnv {
	return newAPIEnvWithStreamerAndCatalog(t, keys, streamer, omp, nil)
}

func newAPIEnvWithStreamerAndCatalog(t *testing.T, keys map[string]string, streamer provider.Streamer, omp *config.OmpConfig, agents *config.AgentsConfig) *apiEnv {
	t.Helper()
	base := t.TempDir()
	dataDir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	for _, p := range []string{dataDir, project, filepath.Join(project, "src")} {
		if err := os.MkdirAll(p, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg := writeAPIConfigWithCatalog(t, base, dataDir, project, keys, []config.ProjectConfig{{ID: "demo", Root: project}}, "127.0.0.1:7443", omp, agents)
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{Name: cfg.NodeName, Limits: config.DefaultLimits()}
	node := New(Runtime{DataDir: dataDir, DeviceListen: cfg.Listen, Streamer: streamer}, st, settings)
	ts := httptest.NewServer(node)
	env := &apiEnv{
		t: t, base: base, dataDir: dataDir, project: project, cfg: cfg, st: st, node: node,
		ts: ts, client: &http.Client{Timeout: 10 * time.Second},
	}
	t.Cleanup(func() {
		node.Shutdown()
		ts.Close()
		_ = st.Close()
	})
	env.token, env.deviceID = env.pair("test phone")
	return env
}

func (e *apiEnv) do(method, path string, body any, token string) (int, []byte) {
	e.t.Helper()
	var reader io.Reader
	if body != nil {
		switch b := body.(type) {
		case []byte:
			reader = bytes.NewReader(b)
		default:
			raw, err := json.Marshal(body)
			if err != nil {
				e.t.Fatal(err)
			}
			reader = bytes.NewReader(raw)
		}
	}
	req, err := http.NewRequest(method, e.ts.URL+path, reader)
	if err != nil {
		e.t.Fatal(err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := e.client.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, raw
}

func (e *apiEnv) pair(name string) (string, string) {
	e.t.Helper()
	pairing, err := store.GeneratePairing(e.dataDir)
	if err != nil {
		e.t.Fatalf("GeneratePairing: %v", err)
	}
	status, raw := e.do(http.MethodPost, "/v1/pair", map[string]any{
		"nodeId": e.cfg.NodeID, "code": pairing.Code, "deviceName": name,
	}, "")
	if status != 200 {
		e.t.Fatalf("pair status = %d body=%s", status, raw)
	}
	var out struct {
		NodeID      string `json:"nodeId"`
		NodeName    string `json:"nodeName"`
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(raw, &out); err != nil {
		e.t.Fatal(err)
	}
	if out.NodeID != e.cfg.NodeID || out.NodeName != e.cfg.NodeName || out.DeviceID == "" || out.DeviceToken == "" {
		e.t.Fatalf("pair response = %+v", out)
	}
	return out.DeviceToken, out.DeviceID
}

func decodeBody[T any](t *testing.T, raw []byte) T {
	t.Helper()
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode %s: %v", raw, err)
	}
	return out
}

func (e *apiEnv) waitWorker(id, wantStatus string) map[string]any {
	e.t.Helper()
	deadline := time.Now().Add(8 * time.Second)
	var last map[string]any
	for time.Now().Before(deadline) {
		status, raw := e.do(http.MethodGet, "/v1/workers/"+id, nil, e.token)
		if status != 200 {
			e.t.Fatalf("get worker status=%d body=%s", status, raw)
		}
		last = decodeBody[map[string]any](e.t, raw)
		if last["status"] == wantStatus {
			return last
		}
		time.Sleep(20 * time.Millisecond)
	}
	e.t.Fatalf("worker %s did not reach %s; last=%v", id, wantStatus, last)
	return nil
}
