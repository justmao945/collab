package main

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/store"
)

func TestSingleBinaryRestartResumesActiveWorkerWithoutToolReplay(t *testing.T) {
	if testing.Short() {
		t.Skip("binary restart test skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	port := freeTCPPort(t, "127.0.0.1")
	listen := fmt.Sprintf("127.0.0.1:%d", port)
	healthBase := "http://" + listen
	cfg := writeTestConfigFile(t, dataDir, project, listen, nil)
	configPath := filepath.Join(dataDir, "config.json")
	configBefore, _ := os.ReadFile(configPath)

	start := func() (*os.Process, chan error, *lockedBuffer) {
		cmd, logs, waitCh := startNodeProcess(t, nodeBin, "serve", "-dataDir", dataDir)
		waitHTTPReady(t, healthBase+"/healthz", 15*time.Second)
		return cmd.Process, waitCh, logs
	}
	proc1, wait1, logs1 := start()
	dead := false
	t.Cleanup(func() {
		if !dead && proc1 != nil {
			_ = proc1.Kill()
			<-wait1
		}
	})
	pairing, err := store.GeneratePairing(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	payload, key := decodePairingPayload(t, pairing)
	if len(payload.Endpoints) != 1 || payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != "ws://"+listen {
		t.Fatalf("endpoints = %+v", payload.Endpoints)
	}
	channelPath := filepath.Join(dataDir, "channel.json")
	channelBefore, err := os.ReadFile(channelPath)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	client1 := dialNode(t, ctx, payload.Endpoints[0].URL, cfg.NodeID, key)
	res := channelRequest(t, ctx, client1, "POST", "/v1/pair", map[string]any{
		"nodeId": cfg.NodeID, "code": pairing.Code, "deviceName": "restart phone",
	}, "")
	if res.status != 200 {
		t.Fatalf("pair = %d %s\nlogs:\n%s", res.status, res.body, logs1.String())
	}
	token := decodeJSON[struct {
		DeviceToken string `json:"deviceToken"`
	}](t, res.body).DeviceToken

	createBody := map[string]any{
		"requestId": "idle-create", "projectId": "demo", "profileId": "good", "title": "Idle task", "brief": "normal idle task",
	}
	res = channelRequest(t, ctx, client1, "POST", "/v1/workers", createBody, token)
	if res.status != 201 {
		t.Fatalf("create idle = %d %s", res.status, res.body)
	}
	createResponse := append([]byte(nil), res.body...)
	idleID := decodeJSON[map[string]any](t, res.body)["id"].(string)
	deadline := time.Now().Add(8 * time.Second)
	for {
		res = channelRequest(t, ctx, client1, "GET", "/v1/workers/"+idleID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "idle" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("idle worker did not finish: %s", res.body)
		}
		time.Sleep(30 * time.Millisecond)
	}
	res = channelRequest(t, ctx, client1, "POST", "/v1/workers", map[string]any{
		"requestId": "active-create", "projectId": "demo", "profileId": "good", "title": "Active task", "brief": "WAIT_ABORT active",
	}, token)
	if res.status != 201 {
		t.Fatalf("create active = %d %s", res.status, res.body)
	}
	activeID := decodeJSON[map[string]any](t, res.body)["id"].(string)
	for {
		res = channelRequest(t, ctx, client1, "GET", "/v1/workers/"+activeID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "running" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("active worker did not start: %s", res.body)
		}
		time.Sleep(30 * time.Millisecond)
	}

	// Hard kill mid-turn. The task file must remain the authority.
	if err := proc1.Signal(syscall.SIGKILL); err != nil {
		t.Fatal(err)
	}
	<-wait1
	dead = true
	time.Sleep(100 * time.Millisecond)

	proc2, wait2, logs2 := start()
	alive2 := true
	t.Cleanup(func() {
		if alive2 && proc2 != nil {
			_ = proc2.Kill()
			<-wait2
		}
	})
	channelAfter, _ := os.ReadFile(channelPath)
	if string(channelBefore) != string(channelAfter) {
		t.Fatal("channel.json changed across restart")
	}
	// Same persistent channel key reconnects; committed creation response
	// replays byte-for-byte after restart.
	client2 := dialNode(t, ctx, payload.Endpoints[0].URL, cfg.NodeID, key)
	res = channelRequest(t, ctx, client2, "POST", "/v1/workers", createBody, token)
	if res.status != 201 || string(res.body) != string(createResponse) {
		t.Fatalf("creation replay after restart = %d %s\nwant %s", res.status, res.body, createResponse)
	}
	deadline = time.Now().Add(8 * time.Second)
	for {
		res = channelRequest(t, ctx, client2, "GET", "/v1/workers/"+activeID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "running" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("active worker did not resume: %s\nlogs:\n%s", res.body, logs2.String())
		}
		time.Sleep(30 * time.Millisecond)
	}
	res = channelRequest(t, ctx, client2, "POST", "/v1/workers/"+activeID+"/abort", map[string]any{"requestId": "abort-after-restart"}, token)
	if res.status != 200 || decodeJSON[map[string]any](t, res.body)["status"] != "cancelled" {
		t.Fatalf("abort after restart = %d %s", res.status, res.body)
	}
	res = channelRequest(t, ctx, client2, "GET", "/v1/workers", nil, token)
	if res.status != 200 || strings.Count(string(res.body), `"id":"`) != 2 {
		t.Fatalf("worker count after restart = %d %s", res.status, res.body)
	}
	if err := proc2.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-wait2:
		alive2 = false
		if err != nil {
			t.Fatalf("node shutdown: %v\nlogs:\n%s", err, logs2.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("node did not shut down")
	}
	configAfter, _ := os.ReadFile(configPath)
	if string(configBefore) != string(configAfter) {
		t.Fatal("Node rewrote config.json")
	}
	if raw, _ := os.ReadFile(channelPath); string(raw) != string(channelBefore) {
		t.Fatal("Node rewrote channel.json")
	}
	entries, _ := os.ReadDir(filepath.Join(dataDir, "tasks"))
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("stale task temp file remains: %s", e.Name())
		}
	}
}
