package api

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/store"
)

var (
	fakeOnce sync.Once
	fakePath string
	fakeErr  error
)

func buildFakeOMP(t *testing.T) string {
	t.Helper()
	fakeOnce.Do(func() {
		dir, err := os.MkdirTemp("", "collab-fakeomp-")
		if err != nil {
			fakeErr = err
			return
		}
		out := filepath.Join(dir, "fakeomp")
		cmd := exec.Command("go", "build", "-o", out, "../../testdata/fakeomp")
		output, err := cmd.CombinedOutput()
		if err != nil {
			fakeErr = fmt.Errorf("build fake omp: %v: %s", err, output)
			return
		}
		fakePath = out
	})
	if fakeErr != nil {
		t.Fatal(fakeErr)
	}
	return fakePath
}

type testEnv struct {
	t           *testing.T
	runtime     Runtime
	settings    config.Settings
	st          *store.Store
	srv         *Server
	ts          *httptest.Server
	adminTS     *httptest.Server
	client      *http.Client
	adminClient *http.Client
	project     string
}

func newTestEnv(t *testing.T) *testEnv {
	t.Helper()
	fake := buildFakeOMP(t)
	base := t.TempDir()
	dataDir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(project, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n\nfunc main() {}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	settings := config.Settings{
		Name:         "test server",
		PublicOrigin: "http://192.168.3.82:7443",
		OMPPath:      fake,
		Limits:       config.DefaultLimits(),
	}
	settings.Limits.EventRetention = 50
	settings.Limits.EventReplayLimit = 50
	settings.Limits.PairingCodeTTLSeconds = 60
	settings.Limits.StartTimeoutSeconds = 10
	settings.Limits.CommandTimeoutSeconds = 5
	settings.Limits.AbortGraceSeconds = 2
	settings.Limits.ParkGraceSeconds = 1
	settings.Limits.LogRetention = 50

	st, err := store.Open(dataDir, settings.Limits.EventRetention, settings.Limits.LogRetention, settings.Limits.MaxProfiles, settings.Limits.MaxDevices)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	if err := st.CreateSettings(&settings); err != nil {
		t.Fatal(err)
	}

	projectDefs := []config.ProjectConfig{
		{ID: "demo", Name: "Demo", Root: project, MaxWorkers: 2},
		{ID: "readonly", Name: "Read Only", Root: project, MaxWorkers: 1},
	}
	for i := range projectDefs {
		p := projectDefs[i]
		if err := config.ValidateProject(&p, settings.Limits); err != nil {
			t.Fatalf("validate test project: %v", err)
		}
		if err := st.CreateProject(&p); err != nil {
			t.Fatalf("create test project: %v", err)
		}
	}
	modelDefs := []config.ModelConfig{
		{
			Alias: "m1", Name: "Model One", Provider: "fake", ModelID: "model-1",
			Efforts: []string{"low", "high"}, DefaultEffort: "low",
		},
		{
			Alias: "ro", Name: "Read Only Model", Provider: "fake", ModelID: "model-ro",
			Efforts: []string{"low"}, DefaultEffort: "low",
		},
	}
	for i := range modelDefs {
		m := modelDefs[i]
		if err := config.ValidateModel(&m); err != nil {
			t.Fatalf("validate test model: %v", err)
		}
		if err := st.CreateModel(&m); err != nil {
			t.Fatalf("create test model: %v", err)
		}
	}
	if err := st.SeedBuiltinDefaults(); err != nil {
		t.Fatalf("seed builtins: %v", err)
	}

	runtime := Runtime{DataDir: dataDir, DeviceListen: "127.0.0.1:7443", AdminListen: "127.0.0.1:8080"}
	srv := New(runtime, st, settings)
	ts := httptest.NewServer(srv)
	adminTS := httptest.NewServer(srv.AdminHandler())
	client := &http.Client{Timeout: 10 * time.Second}
	adminClient := &http.Client{Timeout: 10 * time.Second}
	env := &testEnv{
		t: t, runtime: runtime, settings: settings, st: st, srv: srv,
		ts: ts, adminTS: adminTS, client: client, adminClient: adminClient, project: project,
	}
	t.Cleanup(func() {
		srv.Shutdown()
		ts.Close()
		adminTS.Close()
		_ = st.Close()
	})
	return env
}

func (e *testEnv) doRequest(base string, client *http.Client, method, path string, body any, opts ...func(*http.Request)) (int, []byte) {
	e.t.Helper()
	var reader io.Reader
	if body != nil {
		switch b := body.(type) {
		case []byte:
			reader = bytes.NewReader(b)
		case string:
			reader = strings.NewReader(b)
		default:
			raw, err := json.Marshal(body)
			if err != nil {
				e.t.Fatal(err)
			}
			reader = bytes.NewReader(raw)
		}
	}
	req, err := http.NewRequest(method, base+path, reader)
	if err != nil {
		e.t.Fatal(err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for _, opt := range opts {
		opt(req)
	}
	resp, err := client.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, raw
}

// do hits the LAN plaintext HTTP device listener.
func (e *testEnv) do(method, path string, body any, opts ...func(*http.Request)) (int, []byte) {
	e.t.Helper()
	return e.doRequest(e.ts.URL, e.client, method, path, body, opts...)
}

// adminDo hits the loopback plaintext admin listener.
func (e *testEnv) adminDo(method, path string, body any, opts ...func(*http.Request)) (int, []byte) {
	e.t.Helper()
	return e.doRequest(e.adminTS.URL, e.adminClient, method, path, body, opts...)
}

func withBearer(token string) func(*http.Request) {
	return func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+token) }
}

func withAdminHeader() func(*http.Request) {
	return func(r *http.Request) { r.Header.Set("X-Collab-Admin", "1") }
}

func (e *testEnv) adminReq(method, path string, body any) (int, []byte) {
	e.t.Helper()
	return e.adminDo(method, path, body, withAdminHeader())
}

func decodeJSON[T any](t *testing.T, raw []byte) T {
	t.Helper()
	var out T
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode %s: %v", raw, err)
	}
	return out
}

type pairingViewResp struct {
	Code         string `json:"code"`
	ExpiresAt    string `json:"expiresAt"`
	QRPayload    string `json:"qrPayload"`
	QRPNGDataURL string `json:"qrPngDataUrl"`
	Payload      struct {
		V      int    `json:"v"`
		Origin string `json:"origin"`
		Code   string `json:"code"`
		Name   string `json:"name"`
	} `json:"payload"`
}

func (e *testEnv) pairDevice(name string) string {
	e.t.Helper()
	status, raw := e.adminReq("POST", "/admin/api/pairing", nil)
	if status != 201 {
		e.t.Fatalf("create pairing code status %d: %s", status, raw)
	}
	view := decodeJSON[pairingViewResp](e.t, raw)
	status, raw = e.do("POST", "/v1/pair", map[string]string{"code": view.Code, "deviceName": name})
	if status != 200 {
		e.t.Fatalf("pair status %d: %s", status, raw)
	}
	var paired struct {
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
		ServerName  string `json:"serverName"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil {
		e.t.Fatal(err)
	}
	if paired.DeviceID == "" || paired.DeviceToken == "" || paired.ServerName != "test server" {
		e.t.Fatalf("pair response = %s", raw)
	}
	return paired.DeviceToken
}

func (e *testEnv) createProfile(token string, body map[string]any) map[string]any {
	e.t.Helper()
	status, raw := e.do("POST", "/v1/profiles", body, withBearer(token))
	if status != 201 {
		e.t.Fatalf("create profile status %d: %s", status, raw)
	}
	return decodeJSON[map[string]any](e.t, raw)
}

func (e *testEnv) createWorker(token, requestID, brief string) (int, []byte) {
	e.t.Helper()
	return e.do("POST", "/v1/workers", map[string]any{
		"requestId": requestID, "projectId": "demo", "profileId": "missing", "brief": brief,
	}, withBearer(token))
}

func waitFor(t *testing.T, timeout time.Duration, desc string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", desc)
}
