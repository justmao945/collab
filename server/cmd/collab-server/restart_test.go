package main

import (
	"encoding/json"
	"fmt"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/store"
)

func TestSingleBinaryRestartReconcilesActiveWorkerWithoutReplay(t *testing.T) {
	if testing.Short() {
		t.Skip("binary restart test skipped in -short mode")
	}
	serverBin := buildTestBinaries(t)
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
	baseArgs := []string{
		"-dataDir", dataDir,
		"-listen", fmt.Sprintf("127.0.0.1:%d", devicePort),
		"-adminListen", fmt.Sprintf("127.0.0.1:%d", adminPort),
	}

	startServer := func(extra ...string) (*exec.Cmd, *strings.Builder, chan error) {
		t.Helper()
		args := append(append([]string{}, baseArgs...), extra...)
		cmd, logs, waitCh := startServerProcess(t, serverBin, args...)
		waitHTTPReady(t, adminBase+"/healthz", 15*time.Second)
		waitHTTPReady(t, deviceBase+"/healthz", 15*time.Second)
		return cmd, logs, waitCh
	}

	cmd, logs, waitCh := startServer("-publicOrigin", publicOrigin)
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

	// Configure SQLite settings/project through Admin HTTP.
	res := httpRequest(t, "GET", adminBase+"/admin/api/settings", nil, adminHeaders())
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
	res = httpRequest(t, "PUT", adminBase+"/admin/api/settings", map[string]any{
		"serverName": "restart server", "publicOrigin": publicOrigin,
		"limits": settings.Limits, "revision": settings.Revision,
	}, adminHeaders())
	if res.status != 200 {
		t.Fatalf("update settings = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", adminBase+"/admin/api/projects", map[string]any{
		"id": "demo", "name": "Demo", "root": project, "maxWorkers": 2,
	}, adminHeaders())
	if res.status != 201 {
		t.Fatalf("create project = %d %s", res.status, res.body)
	}

	res = httpRequest(t, "POST", adminBase+"/admin/api/pairing", nil, adminHeaders())
	if res.status != 201 {
		t.Fatalf("pairing = %d %s", res.status, res.body)
	}
	var pairing struct {
		Code    string `json:"code"`
		Payload struct {
			Origin string `json:"origin"`
		} `json:"payload"`
	}
	if err := json.Unmarshal(res.body, &pairing); err != nil || pairing.Payload.Origin != publicOrigin {
		t.Fatalf("pairing view = %s err=%v", res.body, err)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/pair", map[string]string{
		"code": pairing.Code, "deviceName": "phone",
	}, nil)
	if res.status != 200 {
		t.Fatalf("pair = %d %s", res.status, res.body)
	}
	var paired struct {
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(res.body, &paired); err != nil {
		t.Fatal(err)
	}
	deviceHeaders := map[string]string{"Authorization": "Bearer " + paired.DeviceToken}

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

	// Simulate a hard server crash while the worker is mid-turn.
	if err := cmd.Process.Signal(syscall.SIGKILL); err != nil {
		t.Fatal(err)
	}
	select {
	case <-waitCh:
		stopped = true
	case <-time.After(5 * time.Second):
		t.Fatal("server did not die after SIGKILL")
	}
	time.Sleep(150 * time.Millisecond)

	// Simulate crashes that left unfinished idempotency rows for create,
	// steer, and abort request IDs. The next Store.Open must clear only these
	// pending rows before the server serves traffic.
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
	cmd2, logs2, waitCh2 := startServer()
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

	res = httpRequest(t, "GET", adminBase+"/admin/api/settings", nil, adminHeaders())
	if res.status != 200 {
		t.Fatalf("settings after restart = %d %s\nlogs:\n%s", res.status, res.body, logs2.String())
	}
	var persistedSettings struct {
		ServerName   string `json:"serverName"`
		PublicOrigin string `json:"publicOrigin"`
		Revision     int    `json:"revision"`
	}
	if err := json.Unmarshal(res.body, &persistedSettings); err != nil {
		t.Fatal(err)
	}
	if persistedSettings.ServerName != "restart server" || persistedSettings.PublicOrigin != publicOrigin ||
		persistedSettings.Revision != 2 {
		t.Fatalf("settings did not persist across restart: %+v body=%s", persistedSettings, res.body)
	}
	res = httpRequest(t, "GET", adminBase+"/admin/api/projects", nil, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"demo"`) ||
		strings.Contains(string(res.body), "allowWrite") || strings.Contains(string(res.body), "defaultProfileId") {
		t.Fatalf("projects did not persist across restart: %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", adminBase+"/admin/api/models", nil, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"alias":"deepseek-v4.1-flash"`) ||
		!strings.Contains(string(res.body), `"alias":"k3.1-pro"`) {
		t.Fatalf("models did not persist across restart: %d %s", res.status, res.body)
	}
	res = httpRequest(t, "GET", adminBase+"/admin/api/profiles", nil, adminHeaders())
	if res.status != 200 || !strings.Contains(string(res.body), `"id":"task"`) ||
		!strings.Contains(string(res.body), `"id":"designer"`) {
		t.Fatalf("profiles did not persist across restart: %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", adminBase+"/admin/api/pairing", nil, adminHeaders())
	var pairing2 struct {
		Payload struct {
			Origin string `json:"origin"`
		} `json:"payload"`
	}
	if err := json.Unmarshal(res.body, &pairing2); res.status != 201 || err != nil || pairing2.Payload.Origin != publicOrigin {
		t.Fatalf("pairing origin after restart = %d %s err=%v", res.status, res.body, err)
	}

	// Persistent device token and worker records survive; active worker is
	// marked interrupted and never replayed.
	idleAfter := getWorker(idleID)
	if idleAfter["status"] != "idle" || idleAfter["result"] != "Result for: normal idle task" {
		t.Fatalf("idle worker lost across restart: %+v", idleAfter)
	}
	active := getWorker(activeID)
	if active["status"] != "interrupted" || active["result"] != "" || !strings.Contains(fmt.Sprint(active["error"]), "server restarted") {
		t.Fatalf("active worker after restart = %+v\nlogs:\n%s", active, logs2.String())
	}
	time.Sleep(300 * time.Millisecond)
	again := getWorker(activeID)
	if again["status"] != "interrupted" || again["result"] != "" || again["brief"] != "WAIT_ABORT stuck turn" {
		t.Fatalf("interrupted worker was unexpectedly replayed: %+v", again)
	}

	// Pending abort idempotency recovered: a fresh retry returns the persisted
	// terminal worker and completes idempotently.
	abortBody := map[string]any{"requestId": "pending-abort-after-crash"}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+activeID+"/abort", abortBody, deviceHeaders)
	if res.status != 200 {
		t.Fatalf("abort retry after pending recovery = %d %s", res.status, res.body)
	}
	abortRaw := string(res.body)
	var abortResp map[string]any
	if err := json.Unmarshal(res.body, &abortResp); err != nil || abortResp["id"] != activeID || abortResp["status"] != "interrupted" {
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
			t.Fatalf("second server shutdown: %v\nlogs:\n%s", err, logs2.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("second server did not shut down\nlogs:\n%s", logs2.String())
	}
}
