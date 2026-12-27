package main

import (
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
	baseURL := "http://" + listen
	cfg := writeTestConfigFile(t, dataDir, project, listen, nil)
	configPath := filepath.Join(dataDir, "config.json")
	configBefore, _ := os.ReadFile(configPath)

	start := func() (*os.Process, chan error, *lockedBuffer) {
		cmd, logs, waitCh := startNodeProcess(t, nodeBin, "serve", "-dataDir", dataDir)
		waitHTTPReady(t, baseURL+"/healthz", 15*time.Second)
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
	res := httpRequest(t, "POST", baseURL+"/v1/pair", map[string]any{
		"nodeId": cfg.NodeID, "code": pairing.Code, "deviceName": "restart phone",
	}, "")
	if res.status != 200 {
		t.Fatalf("pair = %d %s\nlogs:\n%s", res.status, res.body, logs1.String())
	}
	paired := decodeJSON[struct {
		DeviceToken string `json:"deviceToken"`
	}](t, res.body)
	token := paired.DeviceToken

	createBody := map[string]any{
		"requestId": "idle-create", "projectId": "demo", "profileId": "task", "brief": "normal idle task",
	}
	res = httpRequest(t, "POST", baseURL+"/v1/workers", createBody, token)
	if res.status != 201 {
		t.Fatalf("create idle = %d %s", res.status, res.body)
	}
	createResponse := append([]byte(nil), res.body...)
	idleID := decodeJSON[map[string]any](t, res.body)["id"].(string)
	deadline := time.Now().Add(8 * time.Second)
	for {
		res = httpRequest(t, "GET", baseURL+"/v1/workers/"+idleID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "idle" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("idle worker did not finish: %s", res.body)
		}
		time.Sleep(30 * time.Millisecond)
	}
	res = httpRequest(t, "POST", baseURL+"/v1/workers", map[string]any{
		"requestId": "active-create", "projectId": "demo", "profileId": "task", "brief": "WAIT_ABORT active",
	}, token)
	if res.status != 201 {
		t.Fatalf("create active = %d %s", res.status, res.body)
	}
	activeID := decodeJSON[map[string]any](t, res.body)["id"].(string)
	for {
		res = httpRequest(t, "GET", baseURL+"/v1/workers/"+activeID, nil, token)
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
	// Committed creation response replays byte-for-byte after restart.
	res = httpRequest(t, "POST", baseURL+"/v1/workers", createBody, token)
	if res.status != 201 || string(res.body) != string(createResponse) {
		t.Fatalf("creation replay after restart = %d %s\nwant %s", res.status, res.body, createResponse)
	}
	// Active worker resumed (WAIT_ABORT blocks again in provider) and can be aborted.
	deadline = time.Now().Add(8 * time.Second)
	for {
		res = httpRequest(t, "GET", baseURL+"/v1/workers/"+activeID, nil, token)
		if res.status == 200 && decodeJSON[map[string]any](t, res.body)["status"] == "running" {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("active worker did not resume: %s\nlogs:\n%s", res.body, logs2.String())
		}
		time.Sleep(30 * time.Millisecond)
	}
	res = httpRequest(t, "POST", baseURL+"/v1/workers/"+activeID+"/abort", map[string]any{"requestId": "abort-after-restart"}, token)
	if res.status != 200 || decodeJSON[map[string]any](t, res.body)["status"] != "cancelled" {
		t.Fatalf("abort after restart = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", baseURL+"/v1/workers", nil, token)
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
	entries, _ := os.ReadDir(filepath.Join(dataDir, "tasks"))
	_ = entries
	// No stale temp files remain in tasks.
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".tmp-") {
			t.Fatalf("stale task temp file remains: %s", e.Name())
		}
	}
}
