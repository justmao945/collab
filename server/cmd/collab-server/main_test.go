package main

import (
	"bytes"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

func TestSingleBinarySmokeWithFakeOMP(t *testing.T) {
	if testing.Short() {
		t.Skip("binary smoke skipped in -short mode")
	}
	base := t.TempDir()
	fakeBin := filepath.Join(base, "fakeomp")
	build := exec.Command("go", "build", "-o", fakeBin, "../../testdata/fakeomp")
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("build fake omp: %v\n%s", err, out)
	}
	serverBin := filepath.Join(base, "collab-server")
	build = exec.Command("go", "build", "-o", serverBin, ".")
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("build collab-server: %v\n%s", err, out)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()
	origin := fmt.Sprintf("https://127.0.0.1:%d", port)

	project := filepath.Join(base, "project")
	if err := os.MkdirAll(filepath.Join(project, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(project, "src", "main.go"), []byte("package main\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	adminToken := "smoke-admin-token-0123456789abcdef"
	cfg := map[string]any{
		"name":         "smoke server",
		"listen":       fmt.Sprintf("127.0.0.1:%d", port),
		"publicOrigin": origin,
		"dataDir":      filepath.Join(base, "data"),
		"ompPath":      fakeBin,
		"admin":        map[string]any{"mode": "token", "token": adminToken},
		"projects": []any{
			map[string]any{"id": "smoke", "name": "Smoke", "root": project, "allowWrite": true, "maxWorkers": 1},
		},
		"models": []any{
			map[string]any{"alias": "m1", "name": "Smoke Model", "provider": "fake", "modelId": "model-1", "efforts": []string{"low"}, "defaultEffort": "low", "maxToolPolicy": "read_write"},
		},
		"limits": map[string]any{
			"startTimeoutSeconds":   10,
			"commandTimeoutSeconds": 5,
			"abortGraceSeconds":     2,
			"parkGraceSeconds":      1,
		},
	}
	rawCfg, _ := json.MarshalIndent(cfg, "", "  ")
	cfgPath := filepath.Join(base, "server.json")
	if err := os.WriteFile(cfgPath, rawCfg, 0o600); err != nil {
		t.Fatal(err)
	}

	var logs bytes.Buffer
	cmd := exec.Command(serverBin, "-config", cfgPath)
	cmd.Stdout = &logs
	cmd.Stderr = &logs
	if err := cmd.Start(); err != nil {
		t.Fatalf("start server: %v", err)
	}
	stopped := false
	defer func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			_, _ = cmd.Process.Wait()
		}
	}()

	client := &http.Client{
		Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}},
		Timeout:   10 * time.Second,
	}
	doWithHeaders := func(method, path string, body any, headers map[string]string) (int, http.Header, []byte) {
		t.Helper()
		var r io.Reader
		if body != nil {
			b, _ := json.Marshal(body)
			r = bytes.NewReader(b)
		}
		req, err := http.NewRequest(method, origin+path, r)
		if err != nil {
			t.Fatal(err)
		}
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		for k, v := range headers {
			req.Header.Set(k, v)
		}
		resp, err := client.Do(req)
		if err != nil {
			t.Fatalf("%s %s: %v", method, path, err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, resp.Header, b
	}
	do := func(method, path string, body any, headers map[string]string) (int, []byte) {
		status, _, b := doWithHeaders(method, path, body, headers)
		return status, b
	}

	// Wait for TLS health endpoint.
	healthy := false
	deadline := time.Now().Add(15 * time.Second)
	for time.Now().Before(deadline) {
		resp, err := client.Get(origin + "/healthz")
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode == 200 {
				healthy = true
				break
			}
		}
		time.Sleep(100 * time.Millisecond)
	}
	if !healthy {
		t.Fatalf("server did not become healthy\nlogs:\n%s", logs.String())
	}

	// Embedded production admin bundle is served by the binary with strict MIME types.
	status, htmlHeaders, html := doWithHeaders("GET", "/", nil, nil)
	if status != 200 || !strings.Contains(string(html), `<div id="root">`) || strings.Contains(string(html), "http://") {
		t.Fatalf("embedded admin index status=%d body=%s", status, html)
	}
	if got := htmlHeaders.Get("X-Content-Type-Options"); got != "nosniff" {
		t.Fatalf("embedded admin index X-Content-Type-Options=%q", got)
	}
	var assetPath, cssPath string
	for _, part := range strings.Split(string(html), `"`) {
		if !strings.HasPrefix(part, "/assets/") {
			continue
		}
		if strings.HasSuffix(part, ".js") && assetPath == "" {
			assetPath = part
		}
		if strings.HasSuffix(part, ".css") && cssPath == "" {
			cssPath = part
		}
	}
	if assetPath == "" || cssPath == "" {
		t.Fatalf("no built admin JS/CSS asset referenced in index: %s", html)
	}
	status, jsHeaders, js := doWithHeaders("GET", assetPath, nil, nil)
	if status != 200 || len(js) < 1000 {
		t.Fatalf("embedded admin JS asset status=%d len=%d", status, len(js))
	}
	if got := jsHeaders.Get("X-Content-Type-Options"); got != "nosniff" {
		t.Fatalf("embedded admin JS X-Content-Type-Options=%q", got)
	}
	if ct := strings.ToLower(jsHeaders.Get("Content-Type")); !strings.Contains(ct, "javascript") {
		t.Fatalf("embedded admin JS Content-Type=%q", ct)
	}
	status, cssHeaders, css := doWithHeaders("GET", cssPath, nil, nil)
	if status != 200 || len(css) < 100 {
		t.Fatalf("embedded admin CSS asset status=%d len=%d", status, len(css))
	}
	if got := cssHeaders.Get("X-Content-Type-Options"); got != "nosniff" {
		t.Fatalf("embedded admin CSS X-Content-Type-Options=%q", got)
	}
	if ct := strings.ToLower(cssHeaders.Get("Content-Type")); !strings.HasPrefix(ct, "text/css") {
		t.Fatalf("embedded admin CSS Content-Type=%q", ct)
	}

	adminHeaders := map[string]string{"X-Collab-Admin": "1", "Authorization": "Bearer " + adminToken}
	status, raw := do("GET", "/admin/api/overview", nil, adminHeaders)
	if status != 200 || !strings.Contains(string(raw), `"serverName":"smoke server"`) {
		t.Fatalf("admin overview status=%d body=%s", status, raw)
	}
	status, raw = do("POST", "/admin/api/pairing", nil, adminHeaders)
	if status != 201 {
		t.Fatalf("pairing create status=%d body=%s", status, raw)
	}
	var pairView struct {
		Code    string `json:"code"`
		Payload struct {
			V      int    `json:"v"`
			Origin string `json:"origin"`
			Code   string `json:"code"`
			SPKI   string `json:"spki"`
			Name   string `json:"name"`
		} `json:"payload"`
	}
	if err := json.Unmarshal(raw, &pairView); err != nil || pairView.Payload.V != 1 || pairView.Payload.Origin != origin || pairView.Payload.Name != "smoke server" {
		t.Fatalf("pairing view = %s err=%v", raw, err)
	}
	status, raw = do("POST", "/v1/pair", map[string]string{"code": pairView.Code, "deviceName": "smoke phone"}, nil)
	if status != 200 {
		t.Fatalf("pair status=%d body=%s", status, raw)
	}
	var paired struct {
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil || paired.DeviceToken == "" {
		t.Fatalf("pair response = %s err=%v", raw, err)
	}
	deviceHeaders := map[string]string{"Authorization": "Bearer " + paired.DeviceToken}

	status, raw = do("POST", "/v1/profiles", map[string]any{
		"name": "Smoke Profile", "slug": "smoke-profile", "modelAlias": "m1", "toolPolicy": "read_only",
	}, deviceHeaders)
	if status != 201 {
		t.Fatalf("create profile status=%d body=%s", status, raw)
	}
	var profile struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(raw, &profile); err != nil {
		t.Fatal(err)
	}
	status, raw = do("POST", "/v1/workers", map[string]any{
		"requestId": "smoke-worker-1", "projectId": "smoke", "profileId": profile.ID,
		"brief": "WRITE:src/smoke.txt smoke task",
	}, deviceHeaders)
	if status != 201 {
		t.Fatalf("create worker status=%d body=%s", status, raw)
	}
	var worker struct {
		ID           string   `json:"id"`
		Status       string   `json:"status"`
		Result       string   `json:"result"`
		ChangedPaths []string `json:"changedPaths"`
		Error        string   `json:"error"`
	}
	if err := json.Unmarshal(raw, &worker); err != nil {
		t.Fatal(err)
	}
	var finalStatus string
	deadline = time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		status, raw = do("GET", "/v1/workers/"+worker.ID, nil, deviceHeaders)
		if status != 200 {
			t.Fatalf("get worker status=%d body=%s", status, raw)
		}
		if err := json.Unmarshal(raw, &worker); err != nil {
			t.Fatal(err)
		}
		if worker.Status == "idle" || worker.Status == "failed" || worker.Status == "dead" {
			finalStatus = worker.Status
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if finalStatus != "idle" || worker.Error != "" || worker.Result != "Result for: WRITE:src/smoke.txt smoke task" ||
		len(worker.ChangedPaths) != 1 || worker.ChangedPaths[0] != "src/smoke.txt" {
		t.Fatalf("worker final = %+v status=%s", worker, finalStatus)
	}

	// Admin logs are redacted and exclude both tokens.
	status, raw = do("GET", "/admin/api/logs?limit=100", nil, adminHeaders)
	if status != 200 || strings.Contains(string(raw), paired.DeviceToken) || strings.Contains(string(raw), adminToken) {
		t.Fatalf("admin logs status=%d body=%s", status, raw)
	}

	// Graceful SIGTERM shutdown returns exit 0.
	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	select {
	case err := <-done:
		stopped = true
		if err != nil {
			t.Fatalf("server shutdown: %v\nlogs:\n%s", err, logs.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("server did not shut down\nlogs:\n%s", logs.String())
	}
}
