package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/store"
)

func TestSingleBinarySmokeWithFakeProvider(t *testing.T) {
	if testing.Short() {
		t.Skip("binary smoke skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	port := freeTCPPort(t, "127.0.0.1")
	listen := fmt.Sprintf("127.0.0.1:%d", port)
	baseURL := "http://" + listen
	cfg := writeTestConfigFile(t, dataDir, project, listen, nil)
	configPath := filepath.Join(dataDir, "config.json")
	configBefore, _ := os.ReadFile(configPath)

	cmd, logs, waitCh := startNodeProcess(t, nodeBin, "serve", "-dataDir", dataDir)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})
	waitHTTPReady(t, baseURL+"/healthz", 15*time.Second)
	if _, err := os.Lstat(filepath.Join(dataDir, "control.sock")); !os.IsNotExist(err) {
		t.Fatalf("control socket unexpectedly exists: %v", err)
	}
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter", "fake-opencode-key"} {
		if strings.Contains(logs.String(), forbidden) {
			t.Fatalf("serve output contained %q:\n%s", forbidden, logs.String())
		}
	}

	pairOut, err := store.GeneratePairing(dataDir)
	if err != nil {
		t.Fatalf("GeneratePairing while serve running: %v", err)
	}
	pairRes := httpRequest(t, "POST", baseURL+"/v1/pair", map[string]any{
		"nodeId": cfg.NodeID, "code": pairOut.Code, "deviceName": "smoke phone",
	}, "")
	if pairRes.status != 200 {
		t.Fatalf("pair status=%d body=%s", pairRes.status, pairRes.body)
	}
	paired := decodeJSON[struct {
		NodeID      string `json:"nodeId"`
		NodeName    string `json:"nodeName"`
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
	}](t, pairRes.body)
	if paired.NodeID != cfg.NodeID || paired.NodeName != cfg.NodeName || paired.DeviceID == "" || paired.DeviceToken == "" {
		t.Fatalf("pair response = %+v", paired)
	}
	token := paired.DeviceToken

	res := httpRequest(t, "GET", baseURL+"/v1/node", nil, token)
	if res.status != 200 {
		t.Fatalf("GET node = %d %s", res.status, res.body)
	}
	var node map[string]any
	_ = json.Unmarshal(res.body, &node)
	if len(node) != 4 || node["nodeId"] != cfg.NodeID || node["nodeName"] != cfg.NodeName || node["version"] != "0.1.0" {
		t.Fatalf("node payload = %v", node)
	}
	for _, path := range []string{"/v1/projects", "/v1/agents", "/v1/providers"} {
		res = httpRequest(t, "GET", baseURL+path, nil, token)
		if res.status != 200 || strings.Contains(string(res.body), "fake-opencode-key") || strings.Contains(string(res.body), "prompt") {
			t.Fatalf("GET %s = %d %s", path, res.status, res.body)
		}
	}
	for _, path := range []string{"/v1/logs", "/v1/events", "/v1/ws", "/v1/models", "/v1/profiles", "/v1/devices"} {
		if res := httpRequest(t, "GET", baseURL+path, nil, token); res.status != 404 && res.status != 405 {
			t.Fatalf("removed GET %s status=%d body=%s", path, res.status, res.body)
		}
	}

	// The on-demand qr CLI works while Node runs and never affects it.
	qrOut, err := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	if err != nil || !strings.Contains(qrOut, "█") || strings.Contains(qrOut, "fake-opencode-key") {
		t.Fatalf("running qr = %q err=%v", qrOut, err)
	}

	brief := "Normal display title\nWRITE:src/smoke.txt"
	createRes := httpRequest(t, "POST", baseURL+"/v1/workers", map[string]any{
		"requestId": "smoke-worker-1", "projectId": "demo", "profileId": "task", "brief": brief,
	}, token)
	if createRes.status != 201 {
		t.Fatalf("create worker = %d %s", createRes.status, createRes.body)
	}
	created := decodeJSON[map[string]any](t, createRes.body)
	id := created["id"].(string)
	var detail map[string]any
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		res = httpRequest(t, "GET", baseURL+"/v1/workers/"+id, nil, token)
		if res.status != 200 {
			t.Fatalf("get worker = %d %s", res.status, res.body)
		}
		detail = decodeJSON[map[string]any](t, res.body)
		if detail["status"] == "idle" {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if detail["status"] != "idle" || detail["counts"].(map[string]any)["changedFiles"].(float64) != 1 {
		t.Fatalf("worker detail = %v", detail)
	}
	detailRaw, _ := json.Marshal(detail)
	for _, forbidden := range []string{"result", "brief", "changedPaths", "src/smoke.txt", "written by deterministic", "fake-opencode-key"} {
		if strings.Contains(string(detailRaw), forbidden) {
			t.Fatalf("summary leaked %q: %s", forbidden, detailRaw)
		}
	}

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
	if err := freePortError("127.0.0.1", port); err != nil {
		t.Fatalf("port leaked after shutdown: %v", err)
	}
	configAfter, _ := os.ReadFile(configPath)
	if string(configBefore) != string(configAfter) {
		t.Fatal("Node rewrote config.json")
	}
	entries, _ := os.ReadDir(dataDir)
	for _, e := range entries {
		switch e.Name() {
		case "node.lock", "config.json", "devices.json", "pairing.json", "tasks", "logs":
		default:
			t.Fatalf("unexpected dataDir entry %q", e.Name())
		}
	}
	logEntries, _ := os.ReadDir(filepath.Join(dataDir, "logs"))
	for _, e := range logEntries {
		raw, _ := os.ReadFile(filepath.Join(dataDir, "logs", e.Name()))
		for _, forbidden := range []string{"fake-opencode-key", "Normal display title", "src/smoke.txt", "written by deterministic"} {
			if strings.Contains(string(raw), forbidden) {
				t.Fatalf("diagnostic log leaked %q: %s", forbidden, raw)
			}
		}
	}
}
