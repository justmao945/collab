package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/config"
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
	healthBase := "http://" + listen
	relaySecretRaw := relaySecretB64()
	relaySecret := decodeRelaySecret(t, relaySecretRaw)
	relayWS := startTestRelay(t, relaySecret)
	cfg := writeTestConfigRelay(t, dataDir, project, listen, nil, &config.RelayConfig{URL: relayWS, Secret: relaySecretRaw})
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
	waitHTTPReady(t, healthBase+"/healthz", 15*time.Second)
	if _, err := os.Lstat(filepath.Join(dataDir, "control.sock")); !os.IsNotExist(err) {
		t.Fatalf("control socket unexpectedly exists: %v", err)
	}
	for _, path := range []string{"/v1/node", "/v1/pair", "/v1/workers", "/n/"} {
		if status := httpGETStatus(t, healthBase+path); status != 404 {
			t.Fatalf("plaintext %s status = %d, want 404", path, status)
		}
	}

	pairOut, err := store.GeneratePairing(dataDir)
	if err != nil {
		t.Fatalf("GeneratePairing while serve running: %v", err)
	}
	payload, key := decodePairingPayload(t, pairOut)
	if payload.NodeID != cfg.NodeID || payload.Name != cfg.NodeName {
		t.Fatalf("pairing payload = %+v", payload)
	}
	if len(payload.Endpoints) != 2 ||
		payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != "ws://"+listen ||
		payload.Endpoints[1].Type != "relay" || payload.Endpoints[1].URL != relayWS {
		t.Fatalf("pairing endpoints = %+v", payload.Endpoints)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	lan := dialNode(t, ctx, payload.Endpoints[0].URL, cfg.NodeID, key)
	pairRes := channelRequest(t, ctx, lan, "POST", "/v1/pair", map[string]any{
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

	res := channelRequest(t, ctx, lan, "GET", "/v1/node", nil, token)
	if res.status != 200 {
		t.Fatalf("GET node = %d %s", res.status, res.body)
	}
	var node map[string]any
	_ = json.Unmarshal(res.body, &node)
	if len(node) != 4 || node["nodeId"] != cfg.NodeID || node["nodeName"] != cfg.NodeName || node["version"] != "0.1.0" {
		t.Fatalf("node payload = %v", node)
	}
	for _, path := range []string{"/v1/projects", "/v1/agents", "/v1/providers"} {
		res = channelRequest(t, ctx, lan, "GET", path, nil, token)
		if res.status != 200 || strings.Contains(string(res.body), "fake-opencode-key") || strings.Contains(string(res.body), "prompt") {
			t.Fatalf("GET %s = %d %s", path, res.status, res.body)
		}
	}
	res = channelRequest(t, ctx, lan, "GET", "/v1/agents", nil, token)
	var catalog struct {
		Agents []map[string]any `json:"agents"`
	}
	if err := json.Unmarshal(res.body, &catalog); err != nil || len(catalog.Agents) != 6 {
		t.Fatalf("agents catalog = %d %s err=%v", res.status, res.body, err)
	}
	wantAgentIDs := []string{"small", "omp-small", "good", "omp-good", "slow", "omp-slow"}
	for i, wantID := range wantAgentIDs {
		a := catalog.Agents[i]
		if a["id"] != wantID || a["revision"] != float64(2) ||
			(a["executor"] == "builtin" && a["configured"] != true) {
			t.Fatalf("agent[%d] = %v, want id %s", i, a, wantID)
		}
	}
	for _, path := range []string{"/v1/logs", "/v1/events", "/v1/ws", "/v1/models", "/v1/profiles", "/v1/devices"} {
		if res := channelRequest(t, ctx, lan, "GET", path, nil, token); res.status != 404 && res.status != 405 {
			t.Fatalf("removed GET %s status=%d body=%s", path, res.status, res.body)
		}
	}

	// The on-demand qr CLI works while Node runs and lists endpoints as text.
	qrOut, err := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	if err != nil || !strings.Contains(qrOut, "█") || !strings.Contains(qrOut, "Endpoints:") ||
		!strings.Contains(qrOut, "ws://"+listen) || !strings.Contains(qrOut, relayWS) ||
		strings.Contains(qrOut, "fake-opencode-key") || strings.Contains(qrOut, relaySecretRaw) {
		t.Fatalf("running qr = %q err=%v", qrOut, err)
	}

	brief := "Normal display title\nWRITE:src/smoke.txt"
	createRes := channelRequest(t, ctx, lan, "POST", "/v1/workers", map[string]any{
		"requestId": "smoke-worker-1", "projectId": "demo", "profileId": "good", "title": "Smoke task", "brief": brief,
	}, token)
	if createRes.status != 201 {
		t.Fatalf("create worker = %d %s", createRes.status, createRes.body)
	}
	created := decodeJSON[map[string]any](t, createRes.body)
	if created["profileId"] != "good" || created["profileName"] != "Good Worker" ||
		created["profileRevision"] != float64(2) || created["effort"] != "high" {
		t.Fatalf("created worker = %v", created)
	}
	id := created["id"].(string)
	var detail map[string]any
	deadline := time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		res = channelRequest(t, ctx, lan, "GET", "/v1/workers/"+id, nil, token)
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

	// The same sealed client works through the in-process public relay.
	relayClient := waitChannelDial(t, 8*time.Second, relayWS, cfg.NodeID, key)
	res = channelRequest(t, ctx, relayClient, "GET", "/v1/node", nil, token)
	if res.status != 200 || !strings.Contains(string(res.body), cfg.NodeID) {
		t.Fatalf("relay GET node = %d %s", res.status, res.body)
	}
	relayCreate := channelRequest(t, ctx, relayClient, "POST", "/v1/workers", map[string]any{
		"requestId": "smoke-relay-1", "projectId": "demo", "profileId": "good", "title": "Relay smoke task", "brief": "relay worker",
	}, token)
	if relayCreate.status != 201 {
		t.Fatalf("relay create worker = %d %s", relayCreate.status, relayCreate.body)
	}
	relayID := decodeJSON[map[string]any](t, relayCreate.body)["id"].(string)
	deadline = time.Now().Add(8 * time.Second)
	for time.Now().Before(deadline) {
		res = channelRequest(t, ctx, relayClient, "GET", "/v1/workers/"+relayID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "idle" {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if res.status != 200 || decodeJSON[map[string]any](t, res.body)["status"] != "idle" {
		t.Fatalf("relay worker did not finish: %d %s", res.status, res.body)
	}
	res = channelRequest(t, ctx, relayClient, "GET", "/v1/workers?limit=200", nil, token)
	if res.status != 200 || strings.Count(string(res.body), `"id":"`) != 2 {
		t.Fatalf("relay list = %d %s", res.status, res.body)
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
		case "node.lock", "config.json", "channel.json", "devices.json", "pairing.json", "tasks", "logs", "artifacts":
		default:
			t.Fatalf("unexpected dataDir entry %q", e.Name())
		}
	}
	serveLogs := logs.String()
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter", "fake-opencode-key", relaySecretRaw, payload.Key, token, "Normal display title", "src/smoke.txt", "written by deterministic"} {
		if strings.Contains(serveLogs, forbidden) {
			t.Fatalf("serve output contained %q:\n%s", forbidden, serveLogs)
		}
	}
	logEntries, _ := os.ReadDir(filepath.Join(dataDir, "logs"))
	for _, e := range logEntries {
		raw, _ := os.ReadFile(filepath.Join(dataDir, "logs", e.Name()))
		for _, forbidden := range []string{"fake-opencode-key", relaySecretRaw, payload.Key, token, "Normal display title", "src/smoke.txt", "written by deterministic"} {
			if strings.Contains(string(raw), forbidden) {
				t.Fatalf("diagnostic log leaked %q: %s", forbidden, raw)
			}
		}
	}
}
