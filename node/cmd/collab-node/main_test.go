package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/api"
	"collab/node/internal/config"
	"collab/node/internal/control"
	"collab/node/internal/fakeprovider"
	"collab/node/internal/store"
)

func TestSingleBinarySmokeWithFakeProvider(t *testing.T) {
	if testing.Short() {
		t.Skip("binary smoke skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	for _, alias := range []string{"-data-dir", "-deviceListen", "-device-listen", "-public-origin"} {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		out, err := exec.CommandContext(ctx, nodeBin, "serve", alias, "x").CombinedOutput()
		cancel()
		if err == nil || !strings.Contains(string(out), "flag provided but not defined") {
			t.Fatalf("removed compatibility alias %s accepted: err=%v out=%s", alias, err, out)
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	legacyOut, legacyErr := exec.CommandContext(ctx, nodeBin, "-dataDir", "x").CombinedOutput()
	cancel()
	if legacyErr == nil || !strings.Contains(string(legacyOut), "unknown command") {
		t.Fatalf("legacy implicit serve accepted: err=%v out=%s", legacyErr, legacyOut)
	}
	base := t.TempDir()
	devicePort := freeTCPPort(t, "127.0.0.1")
	deviceBase := fmt.Sprintf("http://127.0.0.1:%d", devicePort)
	publicOrigin := fmt.Sprintf("http://192.168.3.82:%d", devicePort)
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	const token = "collab-node-smoke-device-token"
	seedPairedDevice(t, dataDir, "smoke phone", token)
	deviceHeaders := authHeaders(token)

	args := []string{
		"serve",
		"-dataDir", dataDir,
		"-listen", fmt.Sprintf("127.0.0.1:%d", devicePort),
		"-publicOrigin", publicOrigin,
	}
	cmd, logs, waitCh := startNodeProcess(t, nodeBin, args...)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})

	waitHTTPReady(t, deviceBase+"/healthz", 15*time.Second)
	waitForOutput(t, logs, "local control unix:", 10*time.Second)
	output := logs.String()
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter"} {
		if strings.Contains(output, forbidden) {
			t.Fatalf("serve startup output contained %q:\n%s", forbidden, output)
		}
	}
	if strings.Contains(output, token) {
		t.Fatalf("device token leaked into node output:\n%s", output)
	}
	if info, err := os.Lstat(control.SocketPath(dataDir)); err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("local control socket = %v err=%v", info, err)
	}

	qrOut := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	for _, want := range []string{
		"Scan this QR with the Collab Android app on the same LAN.",
		"Pairing QR expires",
		"█",
	} {
		if !strings.Contains(qrOut, want) {
			t.Fatalf("qr output missing %q:\n%s", want, qrOut)
		}
	}
	if strings.Contains(qrOut, "Press Enter") || strings.Contains(qrOut, token) {
		t.Fatalf("qr output advertised Enter or leaked token:\n%s", qrOut)
	}
	qrOut2 := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	if qrOut == qrOut2 {
		t.Fatalf("qr command did not print a fresh QR:\n%s", qrOut)
	}

	// The single listener serves only /healthz, /v1/pair, and /v1/*.
	if res := httpRequest(t, "GET", deviceBase+"/", nil, nil); res.status != 404 {
		t.Fatalf("GET / status=%d body=%s", res.status, res.body)
	}
	for _, path := range []string{"/index.html", "/assets/app.js", "/config/api/overview", "/admin/api/overview", "/config/api/pairing"} {
		res := httpRequest(t, "GET", deviceBase+path, nil, deviceHeaders)
		if res.status != 404 {
			t.Fatalf("legacy GET %s status=%d body=%s", path, res.status, res.body)
		}
	}
	if res := httpRequest(t, "GET", deviceBase+"/v1/projects", nil, nil); res.status != 401 {
		t.Fatalf("unauthenticated GET /v1/projects status=%d body=%s", res.status, res.body)
	}
	if res := httpRequest(t, "GET", deviceBase+"/v1/catalog", nil, deviceHeaders); res.status != 404 {
		t.Fatalf("GET /v1/catalog status=%d body=%s", res.status, res.body)
	}

	// Configure SQLite-backed settings/projects through authenticated /v1.
	res := httpRequest(t, "GET", deviceBase+"/v1/node", nil, deviceHeaders)
	if res.status != 200 || strings.Contains(string(res.body), "configListen") {
		t.Fatalf("GET /v1/node status=%d body=%s", res.status, res.body)
	}
	var settings struct {
		NodeName     string         `json:"nodeName"`
		PublicOrigin string         `json:"publicOrigin"`
		Revision     int            `json:"revision"`
		Limits       map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(res.body, &settings); err != nil {
		t.Fatal(err)
	}
	if settings.PublicOrigin != publicOrigin || settings.Revision == 0 {
		t.Fatalf("initial settings = %+v", settings)
	}
	settings.Limits["toolTimeoutSeconds"] = 10
	settings.Limits["abortGraceSeconds"] = 2
	putSettings := map[string]any{
		"nodeName": "smoke node", "publicOrigin": publicOrigin,
		"limits": settings.Limits, "revision": settings.Revision,
	}
	res = httpRequest(t, "PUT", deviceBase+"/v1/node", putSettings, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"nodeName":"smoke node"`) {
		t.Fatalf("update settings status=%d body=%s", res.status, res.body)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/projects", map[string]any{
		"id": "smoke", "name": "Smoke", "root": project, "maxWorkers": 1,
	}, deviceHeaders)
	if res.status != 201 || !strings.Contains(string(res.body), `"revision":1`) {
		t.Fatalf("create project status=%d body=%s", res.status, res.body)
	}
	// Built-in models/profiles are seeded in SQLite on first start.
	res = httpRequest(t, "GET", deviceBase+"/v1/models", nil, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"alias":"deepseek-v4.1-flash"`) ||
		!strings.Contains(string(res.body), `"alias":"k3.1-pro"`) {
		t.Fatalf("builtin models missing status=%d body=%s", res.status, res.body)
	}
	res = httpRequest(t, "GET", deviceBase+"/v1/profiles", nil, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"task"`) ||
		!strings.Contains(string(res.body), `"id":"designer"`) {
		t.Fatalf("builtin profiles missing status=%d body=%s", res.status, res.body)
	}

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

	// Device logs are redacted and exclude device tokens.
	res = httpRequest(t, "GET", deviceBase+"/v1/logs?limit=100", nil, deviceHeaders)
	if res.status != 200 || strings.Contains(string(res.body), token) {
		t.Fatalf("logs status=%d body=%s", res.status, res.body)
	}

	// Graceful SIGTERM shutdown returns exit 0 and releases the listener.
	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-waitCh:
		stopped = true
		if err != nil {
			t.Fatalf("node shutdown: %v\nlogs:\n%s", err, logs.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("node did not shut down\nlogs:\n%s", logs.String())
	}
	if err := freePortError(t, "127.0.0.1", devicePort); err != nil {
		t.Fatalf("device port leaked after shutdown: %v", err)
	}
	if _, err := os.Lstat(control.SocketPath(dataDir)); !os.IsNotExist(err) {
		t.Fatalf("control socket remained after shutdown: %v", err)
	}
}

func TestTerminalPairingOutputPairAndDeviceCRUD(t *testing.T) {
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	deviceLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := deviceLn.Addr().(*net.TCPAddr).Port
	publicOrigin := fmt.Sprintf("http://192.168.3.82:%d", port)
	baseURL := "http://" + deviceLn.Addr().String()

	limits := config.DefaultLimits()
	limits.ToolTimeoutSeconds = 5
	limits.AbortGraceSeconds = 2
	limits.EventRetention = 100
	limits.EventReplayLimit = 50
	settings := config.Settings{Name: "terminal test node", PublicOrigin: publicOrigin, Limits: limits}
	if err := config.ValidateSettings(&settings); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(dataDir, limits.EventRetention, limits.LogRetention, limits.MaxProfiles, limits.MaxDevices)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.CreateSettings(&settings); err != nil {
		t.Fatal(err)
	}
	st.ApplyLimits(settings.Limits)
	if err := st.SeedBuiltinDefaults(); err != nil {
		t.Fatal(err)
	}
	projectDef := config.ProjectConfig{ID: "demo", Name: "Demo", Root: project, MaxWorkers: 2}
	if err := config.ValidateProject(&projectDef, limits); err != nil {
		t.Fatal(err)
	}
	if err := st.CreateProject(&projectDef); err != nil {
		t.Fatal(err)
	}
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	if _, err := st.PlanWorkerRecovery(time.Now()); err != nil {
		t.Fatal(err)
	}

	node := api.New(api.Runtime{DataDir: dataDir, DeviceListen: deviceLn.Addr().String(), Streamer: fakeprovider.New()}, st, settings)
	if err := node.RecoverWorkers(); err != nil {
		t.Fatal(err)
	}
	httpServer := &http.Server{Handler: node}
	go func() { _ = httpServer.Serve(deviceLn) }()
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpServer.Shutdown(ctx)
		node.Shutdown()
		_ = st.Close()
	}()
	waitHTTPReady(t, baseURL+"/healthz", 5*time.Second)

	// The terminal output contains the scannable QR and instructions, but never
	// the raw pairing code as plain text.
	first, err := node.CreatePairingCode()
	if err != nil {
		t.Fatal(err)
	}
	var firstOut bytes.Buffer
	printPairingOutput(&firstOut, first)
	if !strings.Contains(firstOut.String(), "Pairing QR expires") || !strings.Contains(firstOut.String(), "█") ||
		!strings.Contains(firstOut.String(), "Scan this QR with the Collab Android app on the same LAN.") {
		t.Fatalf("terminal pairing output = %q", firstOut.String())
	}
	if strings.Contains(firstOut.String(), first.Code) || strings.Contains(firstOut.String(), first.Payload) {
		t.Fatalf("terminal pairing output printed raw code or payload: %q", firstOut.String())
	}
	if strings.Contains(firstOut.String(), "Press Enter") {
		t.Fatalf("non-interactive output advertised Enter refresh: %q", firstOut.String())
	}

	// A fresh terminal QR replaces the prior code; pairing uses the printed code
	// over a real HTTP listener.
	second, err := node.CreatePairingCode()
	if err != nil {
		t.Fatal(err)
	}
	var secondOut bytes.Buffer
	printPairingOutput(&secondOut, second)
	if !strings.Contains(secondOut.String(), "█") || second.Code == first.Code {
		t.Fatalf("refreshed terminal output = %q", secondOut.String())
	}
	res := httpRequest(t, "POST", baseURL+"/v1/pair", map[string]string{"code": first.Code, "deviceName": "phone"}, nil)
	if res.status != 401 {
		t.Fatalf("old printed pairing code = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", baseURL+"/v1/pair", map[string]string{"code": second.Code, "deviceName": "phone"}, nil)
	if res.status != 200 {
		t.Fatalf("pair with printed code = %d %s", res.status, res.body)
	}
	var paired struct {
		DeviceToken string `json:"deviceToken"`
		NodeName    string `json:"nodeName"`
	}
	if err := json.Unmarshal(res.body, &paired); err != nil || paired.DeviceToken == "" || paired.NodeName != "terminal test node" {
		t.Fatalf("pair response = %s err=%v", res.body, err)
	}
	headers := authHeaders(paired.DeviceToken)

	// Node settings and project/model CRUD over the authenticated device API.
	res = httpRequest(t, "GET", baseURL+"/v1/node", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"nodeName":"terminal test node"`) ||
		!strings.Contains(string(res.body), `"publicOrigin":"`+publicOrigin+`"`) ||
		strings.Contains(string(res.body), "configListen") {
		t.Fatalf("GET /v1/node = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", baseURL+"/v1/projects", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"demo"`) || !strings.Contains(string(res.body), `"root":"`) {
		t.Fatalf("GET /v1/projects = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", baseURL+"/v1/projects", map[string]any{
		"id": "term-project", "name": "Terminal Project", "root": project, "maxWorkers": 1,
	}, headers)
	if res.status != 201 {
		t.Fatalf("create project = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "PUT", baseURL+"/v1/projects/term-project", map[string]any{
		"name": "Terminal Project Edited", "root": project, "maxWorkers": 1, "revision": 1,
	}, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"revision":2`) {
		t.Fatalf("update project = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "DELETE", baseURL+"/v1/projects/term-project?revision=2", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"deleted":true`) {
		t.Fatalf("delete project = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", baseURL+"/v1/models", map[string]any{
		"alias": "term-model", "name": "Terminal Model", "provider": "opencode-go",
		"modelId": "deepseek-v4.1-flash", "efforts": []string{"low"}, "defaultEffort": "low",
	}, headers)
	if res.status != 201 {
		t.Fatalf("create model = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "PUT", baseURL+"/v1/models/term-model", map[string]any{
		"name": "Terminal Model Edited", "provider": "opencode-go", "modelId": "deepseek-v4.1-flash",
		"efforts": []string{"low", "high"}, "defaultEffort": "low", "revision": 1,
	}, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"revision":2`) {
		t.Fatalf("update model = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "DELETE", baseURL+"/v1/models/term-model?revision=2", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"deleted":true`) {
		t.Fatalf("delete model = %d %s", res.status, res.body)
	}

	// Synthetic provider key save/clear flow persists and never echoes the key.
	const syntheticKey = "sk-synthetic-terminal-test-key-123"
	res = httpRequest(t, "PUT", baseURL+"/v1/providers/opencode-go/key", map[string]any{"apiKey": syntheticKey}, headers)
	if res.status != 200 || strings.Contains(string(res.body), syntheticKey) ||
		!strings.Contains(string(res.body), `"id":"opencode-go"`) ||
		!strings.Contains(string(res.body), `"configured":true`) {
		t.Fatalf("save provider key = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", baseURL+"/v1/providers", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"configured":true`) || strings.Contains(string(res.body), syntheticKey) {
		t.Fatalf("providers after save = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "DELETE", baseURL+"/v1/providers/opencode-go/key", nil, headers)
	if res.status != 200 || !strings.Contains(string(res.body), `"configured":false`) || strings.Contains(string(res.body), syntheticKey) {
		t.Fatalf("clear provider key = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", baseURL+"/v1/logs?limit=100", nil, headers)
	if res.status != 200 || strings.Contains(string(res.body), syntheticKey) || strings.Contains(string(res.body), paired.DeviceToken) {
		t.Fatalf("logs leaked secrets = %d %s", res.status, res.body)
	}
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
