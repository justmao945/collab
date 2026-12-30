package channel_test

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"collab/node/internal/api"
	"collab/node/internal/channel"
	"collab/node/internal/config"
	"collab/node/internal/fakeprovider"
	"collab/node/internal/idgen"
	"collab/node/internal/store"
)

type e2eEnv struct {
	t       *testing.T
	dataDir string
	cfg     config.NodeConfig
	st      *store.Store
	node    *api.Node
	ts      *httptest.Server
	wsBase  string
	key     []byte
}

func newE2EEnv(t *testing.T) *e2eEnv {
	t.Helper()
	base := t.TempDir()
	dataDir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(project, "src"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	listenAddr := ln.Addr().String()
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: idgen.UUID(), NodeName: "channel e2e node",
		Listen: listenAddr, Projects: []config.ProjectConfig{{ID: "demo", Root: project}},
		ProviderKeys: map[string]string{"opencode-go": "fake-opencode-key"},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	raw, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(raw, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{Name: st.NodeName(), Limits: config.DefaultLimits()}
	node := api.New(api.Runtime{DataDir: st.CanonicalDataDir(), DeviceListen: st.Listen(), Streamer: fakeprovider.New()}, st, settings)
	key, err := st.ChannelKey()
	if err != nil {
		t.Fatal(err)
	}
	srv := &channel.Server{
		Key: key, NodeID: st.NodeID(), NodeName: st.NodeName(), Version: api.Version,
		Handler: node, IdleTimeout: 10 * time.Second,
	}
	ts := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rest, ok := strings.CutPrefix(r.URL.Path, "/n/")
		if !ok || rest == "" || strings.Contains(rest, "/") || r.Method != http.MethodGet {
			http.NotFound(w, r)
			return
		}
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		ctx := channel.WithHost(context.Background(), r.Host)
		_ = srv.ServeApp(ctx, channel.WrapWebSocket(ws))
	}))
	ts.Listener = ln
	ts.Start()
	env := &e2eEnv{t: t, dataDir: dataDir, cfg: cfg, st: st, node: node, ts: ts,
		wsBase: "ws://" + listenAddr, key: key}
	t.Cleanup(func() {
		ts.Close()
		node.Shutdown()
		_ = st.Close()
	})
	return env
}

func (e *e2eEnv) pairAndDial(ctx context.Context) (*channel.Client, string) {
	e.t.Helper()
	out, err := store.GeneratePairing(e.dataDir)
	if err != nil {
		e.t.Fatalf("GeneratePairing: %v", err)
	}
	var payload struct {
		V         int    `json:"v"`
		NodeID    string `json:"nodeId"`
		Key       string `json:"key"`
		Endpoints []struct {
			Type string `json:"type"`
			URL  string `json:"url"`
		} `json:"endpoints"`
		Code string `json:"code"`
	}
	if err := json.Unmarshal([]byte(out.Payload), &payload); err != nil {
		e.t.Fatal(err)
	}
	if payload.V != 2 || payload.NodeID != e.cfg.NodeID || payload.Code != out.Code {
		e.t.Fatalf("pairing payload = %+v", payload)
	}
	key, err := base64.StdEncoding.DecodeString(payload.Key)
	if err != nil || len(key) != 32 {
		e.t.Fatalf("pairing key: %v", err)
	}
	if len(payload.Endpoints) != 1 || payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != e.wsBase {
		e.t.Fatalf("pairing endpoints = %+v", payload.Endpoints)
	}
	client, err := channel.Dial(ctx, payload.Endpoints[0].URL, payload.NodeID, key, channel.WithPingInterval(0))
	if err != nil {
		e.t.Fatalf("Dial: %v", err)
	}
	status, _, body, err := client.Do(ctx, channel.Request{
		Method: "POST", Path: "/v1/pair",
		Headers: map[string]string{"Content-Type": "application/json"},
		Body:    []byte(fmt.Sprintf(`{"nodeId":%q,"code":%q,"deviceName":"e2e phone"}`, e.cfg.NodeID, payload.Code)),
	})
	if err != nil || status != 200 {
		e.t.Fatalf("pair over channel = %d %s err=%v", status, body, err)
	}
	var paired struct {
		NodeID      string `json:"nodeId"`
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(body, &paired); err != nil || paired.NodeID != e.cfg.NodeID || paired.DeviceToken == "" {
		e.t.Fatalf("pair response = %s err=%v", body, err)
	}
	return client, paired.DeviceToken
}

func (e *e2eEnv) do(ctx context.Context, client *channel.Client, token, method, path string, body any) (int, []byte) {
	e.t.Helper()
	var raw []byte
	if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			e.t.Fatal(err)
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
		e.t.Fatalf("%s %s: %v", method, path, err)
	}
	return status, respBody
}

func TestSealedChannelEndToEndPairCreateListSteerAbort(t *testing.T) {
	env := newE2EEnv(t)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	client, token := env.pairAndDial(ctx)
	defer client.Close()

	status, body := env.do(ctx, client, token, "GET", "/v1/node", nil)
	if status != 200 || !strings.Contains(string(body), env.cfg.NodeID) {
		t.Fatalf("GET /v1/node = %d %s", status, body)
	}
	status, body = env.do(ctx, client, "", "GET", "/v1/node", nil)
	if status != 401 {
		t.Fatalf("unauthenticated GET /v1/node = %d %s", status, body)
	}
	for _, path := range []string{"/v1/logs", "/v1/events", "/v1/ws", "/v1/models"} {
		if status, _ := env.do(ctx, client, token, "GET", path, nil); status != 404 && status != 405 {
			t.Fatalf("removed %s status = %d", path, status)
		}
	}

	status, body = env.do(ctx, client, token, "POST", "/v1/workers", map[string]any{
		"requestId": "channel-create-1", "projectId": "demo", "profileId": "task",
		"brief": "Normal title\nWAIT_ABORT active",
	})
	if status != 201 {
		t.Fatalf("create worker = %d %s", status, body)
	}
	var created map[string]any
	if err := json.Unmarshal(body, &created); err != nil {
		t.Fatal(err)
	}
	id, _ := created["id"].(string)
	if id == "" {
		t.Fatalf("created worker = %v", created)
	}
	deadline := time.Now().Add(8 * time.Second)
	for {
		status, body = env.do(ctx, client, token, "GET", "/v1/workers/"+id, nil)
		if status == 200 && strings.Contains(string(body), `"status":"running"`) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("worker did not reach running: %d %s", status, body)
		}
		time.Sleep(20 * time.Millisecond)
	}
	status, body = env.do(ctx, client, token, "GET", "/v1/workers?limit=200", nil)
	if status != 200 || !strings.Contains(string(body), id) {
		t.Fatalf("list workers = %d %s", status, body)
	}
	status, body = env.do(ctx, client, token, "POST", "/v1/workers/"+id+"/steer", map[string]any{
		"requestId": "channel-steer-1", "message": "steer note",
	})
	if status != 200 {
		t.Fatalf("steer = %d %s", status, body)
	}
	status, body = env.do(ctx, client, token, "POST", "/v1/workers/"+id+"/abort", map[string]any{
		"requestId": "channel-abort-1",
	})
	if status != 200 || !strings.Contains(string(body), `"status":"cancelled"`) {
		t.Fatalf("abort = %d %s", status, body)
	}
	status, body = env.do(ctx, client, token, "GET", "/v1/workers", nil)
	if status != 200 || !strings.Contains(string(body), `"status":"cancelled"`) {
		t.Fatalf("final list = %d %s", status, body)
	}
}

func TestSealedChannelHTTPServerRejectsPlaintextV1(t *testing.T) {
	env := newE2EEnv(t)
	resp, err := http.Get(env.ts.URL + "/v1/node")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusNotFound {
		t.Fatalf("plaintext /v1/node status = %d", resp.StatusCode)
	}
}
