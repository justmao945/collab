package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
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
	serverBin, fakeBin := buildTestBinaries(t)
	base := t.TempDir()
	devicePort := freeTCPPort(t, "127.0.0.1")
	adminPort := freeTCPPort(t, "127.0.0.1")
	for adminPort == devicePort {
		adminPort = freeTCPPort(t, "127.0.0.1")
	}
	deviceBase := fmt.Sprintf("http://127.0.0.1:%d", devicePort)
	adminBase := fmt.Sprintf("http://127.0.0.1:%d", adminPort)
	publicOrigin := fmt.Sprintf("http://192.168.3.82:%d", devicePort)
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")

	// Non-loopback admin listeners are rejected before startup.
	for _, badAdmin := range []string{
		fmt.Sprintf("0.0.0.0:%d", freeTCPPort(t, "127.0.0.1")),
		fmt.Sprintf("localhost:%d", freeTCPPort(t, "127.0.0.1")),
	} {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		cmd := exec.CommandContext(ctx, serverBin,
			"-dataDir", filepath.Join(base, "bad-data"),
			"-listen", fmt.Sprintf("127.0.0.1:%d", freeTCPPort(t, "127.0.0.1")),
			"-adminListen", badAdmin,
			"-publicOrigin", publicOrigin,
		)
		out, err := cmd.CombinedOutput()
		cancel()
		if err == nil || !strings.Contains(string(out), "adminListen") {
			t.Fatalf("non-loopback adminListen %q accepted: err=%v out=%s", badAdmin, err, out)
		}
	}

	// An admin bind failure exits non-zero and closes the already-bound device
	// listener rather than leaving a half-running server.
	occupied, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", adminPort))
	if err != nil {
		t.Fatal(err)
	}
	conflictDevicePort := freeTCPPort(t, "127.0.0.1")
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	cmdConflict := exec.CommandContext(ctx, serverBin,
		"-dataDir", filepath.Join(base, "conflict-data"),
		"-listen", fmt.Sprintf("127.0.0.1:%d", conflictDevicePort),
		"-adminListen", fmt.Sprintf("127.0.0.1:%d", adminPort),
		"-publicOrigin", publicOrigin,
	)
	outConflict, errConflict := cmdConflict.CombinedOutput()
	cancel()
	_ = occupied.Close()
	if errConflict == nil || !strings.Contains(string(outConflict), "admin listen") {
		t.Fatalf("admin bind conflict did not fail visibly: err=%v out=%s", errConflict, outConflict)
	}
	if err := freePortError(t, "127.0.0.1", conflictDevicePort); err != nil {
		t.Fatalf("device listener leaked after admin bind failure: %v", err)
	}

	args := []string{
		"-dataDir", dataDir,
		"-listen", fmt.Sprintf("127.0.0.1:%d", devicePort),
		"-adminListen", fmt.Sprintf("127.0.0.1:%d", adminPort),
		"-publicOrigin", publicOrigin,
	}
	cmd, logs, waitCh := startServerProcess(t, serverBin, args...)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})

	waitHTTPReady(t, adminBase+"/healthz", 15*time.Second)
	waitHTTPReady(t, deviceBase+"/healthz", 15*time.Second)

	// Admin UI/API is served over loopback plaintext HTTP only.
	res := httpRequest(t, "GET", adminBase+"/", nil, nil)
	if res.status != 200 || !strings.Contains(string(res.body), `<div id="root">`) {
		t.Fatalf("embedded admin index status=%d body=%s", res.status, res.body)
	}
	if got := res.headers.Get("X-Content-Type-Options"); got != "nosniff" {
		t.Fatalf("embedded admin index X-Content-Type-Options=%q", got)
	}
	var assetPath, cssPath string
	for _, part := range strings.Split(string(res.body), `"`) {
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
		t.Fatalf("no built admin JS/CSS asset referenced in index: %s", res.body)
	}
	res = httpRequest(t, "GET", adminBase+assetPath, nil, nil)
	if res.status != 200 || len(res.body) < 1000 || !strings.Contains(strings.ToLower(res.headers.Get("Content-Type")), "javascript") {
		t.Fatalf("embedded admin JS status=%d ct=%q len=%d", res.status, res.headers.Get("Content-Type"), len(res.body))
	}
	res = httpRequest(t, "GET", adminBase+cssPath, nil, nil)
	if res.status != 200 || len(res.body) < 100 || !strings.HasPrefix(strings.ToLower(res.headers.Get("Content-Type")), "text/css") {
		t.Fatalf("embedded admin CSS status=%d ct=%q len=%d", res.status, res.headers.Get("Content-Type"), len(res.body))
	}

	// Route isolation between the two plaintext listeners.
	if res := httpRequest(t, "GET", deviceBase+"/", nil, nil); res.status != 404 {
		t.Fatalf("LAN device GET / status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "GET", deviceBase+"/admin/api/overview", nil, adminHeaders()); res.status != 404 {
		t.Fatalf("LAN device admin route status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "GET", adminBase+"/admin/api/overview", nil, nil); res.status != 403 {
		t.Fatalf("admin overview without header status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "GET", adminBase+"/admin/api/overview", nil, adminHeaders()); res.status != 200 {
		t.Fatalf("admin overview without credentials status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "GET", adminBase+"/v1/projects", nil, nil); res.status != 404 {
		t.Fatalf("admin plaintext device route status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "POST", adminBase+"/v1/pair", map[string]string{"code": "x", "deviceName": "x"}, nil); res.status != 404 {
		t.Fatalf("admin plaintext pairing status=%d body=%s", res.status, res.body)
	}

	// Configure SQLite-backed settings/projects through Admin APIs; no JSON file.
	res = httpRequest(t, "GET", adminBase+"/admin/api/settings", nil, adminHeaders())
	if res.status != 200 {
		t.Fatalf("get settings status=%d body=%s", res.status, res.body)
	}
	var settings struct {
		ServerName   string         `json:"serverName"`
		PublicOrigin string         `json:"publicOrigin"`
		OMPPath      string         `json:"ompPath"`
		Revision     int            `json:"revision"`
		Limits       map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(res.body, &settings); err != nil {
		t.Fatal(err)
	}
	if settings.PublicOrigin != publicOrigin || settings.Revision == 0 {
		t.Fatalf("initial settings = %+v", settings)
	}
	settings.Limits["startTimeoutSeconds"] = 10
	settings.Limits["commandTimeoutSeconds"] = 5
	settings.Limits["abortGraceSeconds"] = 2
	settings.Limits["parkGraceSeconds"] = 1
	putSettings := map[string]any{
		"serverName": "smoke server", "publicOrigin": publicOrigin, "ompPath": fakeBin,
		"limits": settings.Limits, "revision": settings.Revision,
	}
	res = httpRequest(t, "PUT", adminBase+"/admin/api/settings", putSettings, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"serverName":"smoke server"`) {
		t.Fatalf("update settings status=%d body=%s", res.status, res.body)
	}
	res = httpRequest(t, "POST", adminBase+"/admin/api/projects", map[string]any{
		"id": "smoke", "name": "Smoke", "root": project, "maxWorkers": 1,
	}, adminHeaders())
	if res.status != 201 || !strings.Contains(string(res.body), `"revision":1`) {
		t.Fatalf("create project status=%d body=%s", res.status, res.body)
	}
	// Built-in models/profiles are seeded in SQLite on first start.
	res = httpRequest(t, "GET", adminBase+"/admin/api/models", nil, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"alias":"deepseek-v4.1-flash"`) ||
		!strings.Contains(string(res.body), `"alias":"k3.1-pro"`) {
		t.Fatalf("builtin models missing status=%d body=%s", res.status, res.body)
	}
	res = httpRequest(t, "GET", adminBase+"/admin/api/profiles", nil, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"task"`) ||
		!strings.Contains(string(res.body), `"id":"designer"`) {
		t.Fatalf("builtin profiles missing status=%d body=%s", res.status, res.body)
	}

	// Pairing QR uses the HTTP publicOrigin and carries no SPKI field.
	res = httpRequest(t, "POST", adminBase+"/admin/api/pairing", nil, adminHeaders())
	if res.status != 201 {
		t.Fatalf("pairing create status=%d body=%s", res.status, res.body)
	}
	var pairView struct {
		Code    string `json:"code"`
		Payload struct {
			V      int    `json:"v"`
			Origin string `json:"origin"`
			Code   string `json:"code"`
			Name   string `json:"name"`
		} `json:"payload"`
		QRPayload string `json:"qrPayload"`
	}
	if err := json.Unmarshal(res.body, &pairView); err != nil || pairView.Payload.V != 1 ||
		pairView.Payload.Origin != publicOrigin || pairView.Payload.Name != "smoke server" {
		t.Fatalf("pairing view = %s err=%v", res.body, err)
	}
	if strings.Contains(string(res.body), "spki") || strings.Contains(pairView.QRPayload, "spki") ||
		strings.Contains(pairView.QRPayload, "https://") {
		t.Fatalf("pairing response leaked stale TLS fields: %s", res.body)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/pair", map[string]string{
		"code": pairView.Code, "deviceName": "smoke phone",
	}, nil)
	if res.status != 200 {
		t.Fatalf("pair status=%d body=%s", res.status, res.body)
	}
	var paired struct {
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(res.body, &paired); err != nil || paired.DeviceToken == "" {
		t.Fatalf("pair response = %s err=%v", res.body, err)
	}
	deviceHeaders := map[string]string{"Authorization": "Bearer " + paired.DeviceToken}

	res = httpRequest(t, "POST", deviceBase+"/v1/workers", map[string]any{
		"requestId": "smoke-worker-1", "projectId": "smoke", "profileId": "task",
		"brief": "WRITE:src/smoke.txt smoke task",
	}, deviceHeaders)
	if res.status != 201 {
		t.Fatalf("create worker status=%d body=%s", res.status, res.body)
	}
	var worker struct {
		ID           string   `json:"id"`
		Status       string   `json:"status"`
		Result       string   `json:"result"`
		ChangedPaths []string `json:"changedPaths"`
		Error        string   `json:"error"`
	}
	if err := json.Unmarshal(res.body, &worker); err != nil {
		t.Fatal(err)
	}
	var finalStatus string
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		res = httpRequest(t, "GET", deviceBase+"/v1/workers/"+worker.ID, nil, deviceHeaders)
		if res.status != 200 {
			t.Fatalf("get worker status=%d body=%s", res.status, res.body)
		}
		if err := json.Unmarshal(res.body, &worker); err != nil {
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

	// Admin logs are redacted and exclude device tokens.
	res = httpRequest(t, "GET", adminBase+"/admin/api/logs?limit=100", nil, adminHeaders())
	if res.status != 200 || strings.Contains(string(res.body), paired.DeviceToken) {
		t.Fatalf("admin logs status=%d body=%s", res.status, res.body)
	}

	// Graceful SIGTERM shutdown returns exit 0 and releases both ports.
	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-waitCh:
		stopped = true
		if err != nil {
			t.Fatalf("server shutdown: %v\nlogs:\n%s", err, logs.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("server did not shut down\nlogs:\n%s", logs.String())
	}
	if err := freePortError(t, "127.0.0.1", devicePort); err != nil {
		t.Fatalf("device port leaked after shutdown: %v", err)
	}
	if err := freePortError(t, "127.0.0.1", adminPort); err != nil {
		t.Fatalf("admin port leaked after shutdown: %v", err)
	}
}

func startServerProcess(t *testing.T, serverBin string, args ...string) (*exec.Cmd, *strings.Builder, chan error) {
	t.Helper()
	var logs strings.Builder
	cmd := exec.Command(serverBin, args...)
	cmd.Stdout = &logs
	cmd.Stderr = &logs
	if err := cmd.Start(); err != nil {
		t.Fatalf("start server: %v", err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	return cmd, &logs, waitCh
}
