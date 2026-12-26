package api

import (
	"bytes"
	"crypto/tls"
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
	"collab/server/internal/tlsutil"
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
	cfg         *config.Config
	st          *store.Store
	srv         *Server
	tlsRes      *tlsutil.Result
	ts          *httptest.Server
	client      *http.Client
	adminToken  string
	adminCookie *http.Cookie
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
	adminToken := "0123456789abcdef0123456789abcdef"
	cfgObj := map[string]any{
		"name":         "test server",
		"listen":       "127.0.0.1:7443",
		"publicOrigin": "https://127.0.0.1:7443",
		"dataDir":      dataDir,
		"ompPath":      fake,
		"admin":        map[string]any{"mode": "token", "token": adminToken},
		"projects": []any{
			map[string]any{"id": "demo", "name": "Demo", "root": project, "allowWrite": true, "maxWorkers": 2},
			map[string]any{"id": "readonly", "name": "Read Only", "root": project, "allowWrite": false, "maxWorkers": 1},
		},
		"models": []any{
			map[string]any{"alias": "m1", "name": "Model One", "provider": "fake", "modelId": "model-1", "efforts": []string{"low", "high"}, "defaultEffort": "low", "maxToolPolicy": "read_write"},
			map[string]any{"alias": "ro", "name": "Read Only Model", "provider": "fake", "modelId": "model-ro", "efforts": []string{"low"}, "defaultEffort": "low", "maxToolPolicy": "read_only"},
		},
		"limits": map[string]any{
			"eventRetention":        50,
			"eventReplayLimit":      50,
			"pairingCodeTTLSeconds": 60,
			"startTimeoutSeconds":   10,
			"commandTimeoutSeconds": 5,
			"abortGraceSeconds":     2,
			"parkGraceSeconds":      1,
			"logRetention":          50,
		},
	}
	raw, _ := json.MarshalIndent(cfgObj, "", "  ")
	cfgPath := filepath.Join(base, "server.json")
	if err := os.WriteFile(cfgPath, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := config.Load(cfgPath)
	if err != nil {
		t.Fatalf("load test config: %v", err)
	}
	st, err := store.Open(cfg.DataDir, cfg.Limits.EventRetention, cfg.Limits.LogRetention, cfg.Limits.MaxProfiles, cfg.Limits.MaxDevices)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	tlsRes, err := tlsutil.LoadOrCreate(cfg)
	if err != nil {
		t.Fatal(err)
	}
	srv := New(cfg, st, tlsRes)
	ts := httptest.NewUnstartedServer(srv)
	ts.TLS = &tls.Config{Certificates: []tls.Certificate{tlsRes.Certificate}, MinVersion: tls.VersionTLS12}
	ts.StartTLS()
	client := &http.Client{
		Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}},
		Timeout:   10 * time.Second,
	}
	env := &testEnv{t: t, cfg: cfg, st: st, srv: srv, tlsRes: tlsRes, ts: ts, client: client, adminToken: adminToken, project: project}
	t.Cleanup(func() {
		srv.Shutdown()
		ts.Close()
		_ = st.Close()
	})
	return env
}

func (e *testEnv) adminLogin() *http.Cookie {
	e.t.Helper()
	if e.adminCookie != nil {
		return e.adminCookie
	}
	req, _ := http.NewRequest("POST", e.ts.URL+"/admin/api/session", strings.NewReader(`{"token":"`+e.adminToken+`"}`))
	req.Header.Set("X-Collab-Admin", "1")
	req.Header.Set("Content-Type", "application/json")
	resp, err := e.client.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		b, _ := io.ReadAll(resp.Body)
		e.t.Fatalf("admin login status %d: %s", resp.StatusCode, b)
	}
	for _, c := range resp.Cookies() {
		if c.Name == "collab_admin" {
			e.adminCookie = c
		}
	}
	if e.adminCookie == nil {
		e.t.Fatal("admin login did not set cookie")
	}
	return e.adminCookie
}

func (e *testEnv) do(method, path string, body any, opts ...func(*http.Request)) (int, []byte) {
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
	req, err := http.NewRequest(method, e.ts.URL+path, reader)
	if err != nil {
		e.t.Fatal(err)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for _, opt := range opts {
		opt(req)
	}
	resp, err := e.client.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, raw
}

func withBearer(token string) func(*http.Request) {
	return func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+token) }
}

func withAdminHeader() func(*http.Request) {
	return func(r *http.Request) { r.Header.Set("X-Collab-Admin", "1") }
}

func (e *testEnv) adminReq(method, path string, body any) (int, []byte) {
	e.t.Helper()
	c := e.adminLogin()
	return e.do(method, path, body, withAdminHeader(), func(r *http.Request) { r.AddCookie(c) })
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
		SPKI   string `json:"spki"`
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
