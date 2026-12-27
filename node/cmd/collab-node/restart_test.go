package main

import (
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/control"
	"collab/node/internal/store"
)

func TestSingleBinaryRestartResumesActiveWorkerWithoutToolReplay(t *testing.T) {
	if testing.Short() {
		t.Skip("binary restart test skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	base := t.TempDir()
	devicePort := freeTCPPort(t, "127.0.0.1")
	deviceBase := fmt.Sprintf("http://127.0.0.1:%d", devicePort)
	publicOrigin := fmt.Sprintf("http://192.168.3.82:%d", devicePort)
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	const token = "restart-test-device-token"
	seedPairedDevice(t, dataDir, "restart phone", token)
	deviceHeaders := authHeaders(token)
	baseArgs := []string{
		"serve",
		"-dataDir", dataDir,
		"-listen", fmt.Sprintf("127.0.0.1:%d", devicePort),
	}

	startNode := func(extra ...string) (*exec.Cmd, *lockedBuffer, chan error) {
		t.Helper()
		args := append(append([]string{}, baseArgs...), extra...)
		cmd, logs, waitCh := startNodeProcess(t, nodeBin, args...)
		waitHTTPReady(t, deviceBase+"/healthz", 15*time.Second)
		waitForOutput(t, logs, "local control unix:", 10*time.Second)
		return cmd, logs, waitCh
	}

	cmd, logs, waitCh := startNode("-publicOrigin", publicOrigin)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			select {
			case <-waitCh:
			case <-time.After(5 * time.Second):
			}
		}
	})

	// Configure SQLite settings/project through authenticated /v1.
	res := httpRequest(t, "GET", deviceBase+"/v1/node", nil, deviceHeaders)
	if res.status != 200 {
		t.Fatalf("get settings = %d %s\nlogs:\n%s", res.status, res.body, logs.String())
	}
	var settings struct {
		Revision int            `json:"revision"`
		Limits   map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(res.body, &settings); err != nil {
		t.Fatal(err)
	}
	settings.Limits["toolTimeoutSeconds"] = 10
	settings.Limits["abortGraceSeconds"] = 2
	res = httpRequest(t, "PUT", deviceBase+"/v1/node", map[string]any{
		"nodeName": "restart node", "publicOrigin": publicOrigin,
		"limits": settings.Limits, "revision": settings.Revision,
	}, deviceHeaders)
	if res.status != 200 {
		t.Fatalf("update settings = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/projects", map[string]any{
		"id": "demo", "name": "Demo", "root": project, "maxWorkers": 2,
	}, deviceHeaders)
	if res.status != 201 {
		t.Fatalf("create project = %d %s", res.status, res.body)
	}
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter"} {
		if strings.Contains(logs.String(), forbidden) {
			t.Fatalf("serve output contained %q:\n%s", forbidden, logs.String())
		}
	}
	if _, err := os.Lstat(control.SocketPath(dataDir)); err != nil {
		t.Fatalf("control socket missing after serve start: %v", err)
	}

	mkWorker := func(reqID, brief string) string {
		t.Helper()
		res := httpRequest(t, "POST", deviceBase+"/v1/workers", map[string]any{
			"requestId": reqID, "projectId": "demo", "profileId": "task", "brief": brief,
		}, deviceHeaders)
		if res.status != 201 {
			t.Fatalf("worker create = %d %s\nlogs:\n%s", res.status, res.body, logs.String())
		}
		var wk struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(res.body, &wk); err != nil {
			t.Fatal(err)
		}
		return wk.ID
	}
	getWorker := func(id string) map[string]any {
		t.Helper()
		res := httpRequest(t, "GET", deviceBase+"/v1/workers/"+id, nil, deviceHeaders)
		if res.status != 200 {
			t.Fatalf("worker get = %d %s", res.status, res.body)
		}
		var wk map[string]any
		if err := json.Unmarshal(res.body, &wk); err != nil {
			t.Fatal(err)
		}
		return wk
	}
	waitStatus := func(id, want string, timeout time.Duration) map[string]any {
		t.Helper()
		deadline := time.Now().Add(timeout)
		var last map[string]any
		for time.Now().Before(deadline) {
			last = getWorker(id)
			if last["status"] == want {
				return last
			}
			time.Sleep(40 * time.Millisecond)
		}
		t.Fatalf("worker %s did not reach %s: %+v\nlogs:\n%s", id, want, last, logs.String())
		return nil
	}

	idleID := mkWorker("idle-1", "normal idle task")
	idle := waitStatus(idleID, "idle", 8*time.Second)
	if idle["result"] != "Result for: normal idle task" {
		t.Fatalf("idle result = %+v", idle)
	}
	activeID := mkWorker("active-1", "WAIT_ABORT stuck turn")
	waitStatus(activeID, "running", 8*time.Second)

	// Simulate a hard node crash while the worker is mid-turn.
	if err := cmd.Process.Signal(syscall.SIGKILL); err != nil {
		t.Fatal(err)
	}
	select {
	case <-waitCh:
		stopped = true
	case <-time.After(5 * time.Second):
		t.Fatal("node did not die after SIGKILL")
	}
	time.Sleep(150 * time.Millisecond)
	if info, err := os.Lstat(control.SocketPath(dataDir)); err != nil || info.Mode()&os.ModeSocket == 0 {
		t.Fatalf("stale control socket missing after SIGKILL: info=%v err=%v", info, err)
	}

	// Simulate crashes that left unfinished idempotency rows for create,
	// steer, and abort request IDs. The next Store.Open must clear only these
	// pending rows before the node serves traffic.
	crashStore, err := store.Open(dataDir, config.DefaultLimits().EventRetention, config.DefaultLimits().LogRetention,
		config.DefaultLimits().MaxProfiles, config.DefaultLimits().MaxDevices)
	if err != nil {
		t.Fatalf("open store to seed pending idempotency: %v", err)
	}
	for _, row := range []struct{ id, action string }{
		{id: "pending-create-after-crash", action: "worker.create"},
		{id: "pending-steer-after-crash", action: "worker.steer:" + activeID},
		{id: "pending-abort-after-crash", action: "worker.abort:" + activeID},
	} {
		if _, exists, err := crashStore.BeginIdempotency(row.id, row.action, "stale-hash"); err != nil || exists {
			t.Fatalf("seed pending idempotency %s = exists %v err %v", row.id, exists, err)
		}
	}
	if err := crashStore.Close(); err != nil {
		t.Fatalf("close seeded store: %v", err)
	}

	// Restart without -publicOrigin: settings/projects/models and the HTTP
	// publicOrigin must come from SQLite.
	cmd2, logs2, waitCh2 := startNode()
	stopped2 := false
	t.Cleanup(func() {
		if !stopped2 && cmd2.Process != nil {
			_ = cmd2.Process.Kill()
			select {
			case <-waitCh2:
			case <-time.After(5 * time.Second):
			}
		}
	})

	res = httpRequest(t, "GET", deviceBase+"/v1/node", nil, deviceHeaders)
	if res.status != 200 {
		t.Fatalf("settings after restart = %d %s\nlogs:\n%s", res.status, res.body, logs2.String())
	}
	var persistedSettings struct {
		NodeName     string `json:"nodeName"`
		PublicOrigin string `json:"publicOrigin"`
		Revision     int    `json:"revision"`
	}
	if err := json.Unmarshal(res.body, &persistedSettings); err != nil {
		t.Fatal(err)
	}
	if persistedSettings.NodeName != "restart node" || persistedSettings.PublicOrigin != publicOrigin ||
		persistedSettings.Revision != 2 {
		t.Fatalf("settings did not persist across restart: %+v body=%s", persistedSettings, res.body)
	}
	res = httpRequest(t, "GET", deviceBase+"/v1/projects", nil, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"demo"`) ||
		strings.Contains(string(res.body), "allowWrite") || strings.Contains(string(res.body), "defaultProfileId") {
		t.Fatalf("projects did not persist across restart: %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", deviceBase+"/v1/models", nil, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"alias":"deepseek-v4.1-flash"`) ||
		!strings.Contains(string(res.body), `"alias":"k3.1-pro"`) {
		t.Fatalf("models did not persist across restart: %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", deviceBase+"/v1/profiles", nil, deviceHeaders)
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"task"`) ||
		!strings.Contains(string(res.body), `"id":"designer"`) {
		t.Fatalf("profiles did not persist across restart: %d %s", res.status, res.body)
	}
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter"} {
		if strings.Contains(logs2.String(), forbidden) {
			t.Fatalf("restart serve output contained %q:\n%s", forbidden, logs2.String())
		}
	}
	if info, err := os.Lstat(control.SocketPath(dataDir)); err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("control socket after restart/in-place stale replacement = %v err=%v", info, err)
	}

	// Persistent device token and worker records survive; the active worker
	// resumes its same turn/provider request rather than being marked
	// interrupted. Its persisted context prevents duplicate initial messages.
	idleAfter := getWorker(idleID)
	if idleAfter["status"] != "idle" || idleAfter["result"] != "Result for: normal idle task" {
		t.Fatalf("idle worker lost across restart: %+v", idleAfter)
	}
	active := getWorker(activeID)
	if active["status"] != "running" || active["result"] != "" || active["error"] != "" ||
		active["brief"] != "WAIT_ABORT stuck turn" || active["turn"] != float64(1) {
		t.Fatalf("active worker after restart = %+v\nlogs:\n%s", active, logs2.String())
	}
	time.Sleep(300 * time.Millisecond)
	again := getWorker(activeID)
	if again["status"] != "running" || again["turn"] != float64(1) || again["brief"] != "WAIT_ABORT stuck turn" {
		t.Fatalf("resumed worker state changed unexpectedly: %+v", again)
	}

	// Pending abort idempotency recovered: a fresh retry cancels the resumed
	// running worker and completes idempotently.
	abortBody := map[string]any{"requestId": "pending-abort-after-crash"}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+activeID+"/abort", abortBody, deviceHeaders)
	if res.status != 200 {
		t.Fatalf("abort retry after pending recovery = %d %s", res.status, res.body)
	}
	abortRaw := string(res.body)
	var abortResp map[string]any
	if err := json.Unmarshal(res.body, &abortResp); err != nil || abortResp["id"] != activeID || abortResp["status"] != "cancelled" {
		t.Fatalf("abort retry response = %s err=%v", res.body, err)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+activeID+"/abort", abortBody, deviceHeaders)
	if res.status != 200 || string(res.body) != abortRaw {
		t.Fatalf("abort retry replay = %d %s, want %s", res.status, res.body, abortRaw)
	}

	// Pending steer idempotency recovered: retry reaches normal validation
	// instead of a permanent request_in_progress, and replay stays idempotent.
	steerBody := map[string]any{"requestId": "pending-steer-after-crash", "message": "after crash"}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+activeID+"/steer", steerBody, deviceHeaders)
	if res.status != 409 || !strings.Contains(string(res.body), `"code":"worker_not_running"`) {
		t.Fatalf("steer retry after pending recovery = %d %s", res.status, res.body)
	}
	steerRaw := string(res.body)
	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+activeID+"/steer", steerBody, deviceHeaders)
	if res.status != 409 || string(res.body) != steerRaw {
		t.Fatalf("steer retry replay = %d %s, want %s", res.status, res.body, steerRaw)
	}

	// Pending create idempotency recovered: retry creates one Worker, and its
	// replay returns the identical committed response without duplication.
	createBody := map[string]any{
		"requestId": "pending-create-after-crash", "projectId": "demo", "profileId": "task",
		"brief": "created after pending recovery",
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers", createBody, deviceHeaders)
	if res.status != 201 {
		t.Fatalf("create retry after pending recovery = %d %s", res.status, res.body)
	}
	createRaw := string(res.body)
	res = httpRequest(t, "POST", deviceBase+"/v1/workers", createBody, deviceHeaders)
	if res.status != 201 || string(res.body) != createRaw {
		t.Fatalf("create retry replay = %d %s, want %s", res.status, res.body, createRaw)
	}
	res = httpRequest(t, "GET", deviceBase+"/v1/workers", nil, deviceHeaders)
	var workerList struct {
		Workers []struct {
			Brief string `json:"brief"`
		} `json:"workers"`
	}
	createdCount := 0
	if err := json.Unmarshal(res.body, &workerList); err == nil {
		for _, worker := range workerList.Workers {
			if worker.Brief == "created after pending recovery" {
				createdCount++
			}
		}
	}
	if res.status != 200 || createdCount != 1 {
		t.Fatalf("workers after create recovery = %d count=%d %s", res.status, createdCount, res.body)
	}

	if err := cmd2.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-waitCh2:
		stopped2 = true
		if err != nil {
			t.Fatalf("second node shutdown: %v\nlogs:\n%s", err, logs2.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("second node did not shut down\nlogs:\n%s", logs2.String())
	}
	if _, err := os.Lstat(control.SocketPath(dataDir)); !os.IsNotExist(err) {
		t.Fatalf("control socket remained after second shutdown: %v", err)
	}
}
