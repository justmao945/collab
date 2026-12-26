package main

import (
	"context"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/control"
)

func TestServeAndQRProcessLifecycle(t *testing.T) {
	if testing.Short() {
		t.Skip("binary QR lifecycle test skipped in -short mode")
	}
	nodeBin := buildTestBinaries(t)
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	if err := os.MkdirAll(dataDir, 0o755); err != nil {
		t.Fatal(err)
	}
	const token = "serve-qr-lifecycle-device-token"
	seedPairedDevice(t, dataDir, "qr lifecycle phone", token)
	devicePort := freeTCPPort(t, "127.0.0.1")
	deviceBase := fmt.Sprintf("http://127.0.0.1:%d", devicePort)
	publicOrigin := fmt.Sprintf("http://192.168.3.82:%d", devicePort)
	headers := authHeaders(token)

	cmd, logs, waitCh := startNodeProcess(t, nodeBin, "serve",
		"-dataDir", dataDir,
		"-listen", fmt.Sprintf("127.0.0.1:%d", devicePort),
		"-publicOrigin", publicOrigin,
	)
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})
	waitHTTPReady(t, deviceBase+"/healthz", 15*time.Second)
	waitForOutput(t, logs, "local control unix:", 10*time.Second)

	dirInfo, err := os.Stat(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	if dirInfo.Mode().Perm() != 0o700 {
		t.Fatalf("dataDir permissions = %o, want 0700", dirInfo.Mode().Perm())
	}
	socketPath := control.SocketPath(dataDir)
	socketInfo, err := os.Lstat(socketPath)
	if err != nil {
		t.Fatalf("control socket missing: %v", err)
	}
	if socketInfo.Mode()&os.ModeSocket == 0 || socketInfo.Mode().Perm() != 0o600 {
		t.Fatalf("control socket mode=%v perm=%o, want socket 0600", socketInfo.Mode(), socketInfo.Mode().Perm())
	}
	serveOutput := logs.String()
	for _, forbidden := range []string{"█", "Scan this QR", "Pairing QR expires", "Press Enter"} {
		if strings.Contains(serveOutput, forbidden) {
			t.Fatalf("serve output contained %q:\n%s", forbidden, serveOutput)
		}
	}

	qrOut1 := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	qrOut2 := runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	if qrOut1 == qrOut2 {
		t.Fatalf("qr command did not print a fresh QR on repeat:\n%s", qrOut1)
	}
	for _, out := range []string{qrOut1, qrOut2} {
		for _, want := range []string{
			"Scan this QR with the Collab Android app on the same LAN.",
			"Pairing QR expires",
			"█",
		} {
			if !strings.Contains(out, want) {
				t.Fatalf("qr output missing %q:\n%s", want, out)
			}
		}
		if strings.Contains(out, "Press Enter") || strings.Contains(out, token) {
			t.Fatalf("qr output advertised Enter or leaked token:\n%s", out)
		}
	}

	if res := httpRequest(t, "GET", deviceBase+"/healthz", nil, nil); res.status != 200 {
		t.Fatalf("health after qr client exit = %d %s", res.status, res.body)
	}

	res := httpRequest(t, "GET", deviceBase+"/v1/node", nil, headers)
	if res.status != 200 {
		t.Fatalf("get node = %d %s\nlogs:\n%s", res.status, res.body, logs.String())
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
		"nodeName": "qr lifecycle node", "publicOrigin": publicOrigin,
		"limits": settings.Limits, "revision": settings.Revision,
	}, headers)
	if res.status != 200 {
		t.Fatalf("update node = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/projects", map[string]any{
		"id": "demo", "name": "Demo", "root": project, "maxWorkers": 2,
	}, headers)
	if res.status != 201 {
		t.Fatalf("create project = %d %s", res.status, res.body)
	}
	res = httpRequest(t, "POST", deviceBase+"/v1/workers", map[string]any{
		"requestId": "qr-running-worker", "projectId": "demo", "profileId": "task",
		"brief": "WAIT_ABORT qr client must not stop workers",
	}, headers)
	if res.status != 201 {
		t.Fatalf("create worker = %d %s", res.status, res.body)
	}
	var worker struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(res.body, &worker); err != nil {
		t.Fatal(err)
	}
	waitWorker := func(want string) {
		t.Helper()
		deadline := time.Now().Add(8 * time.Second)
		var last map[string]any
		for time.Now().Before(deadline) {
			res := httpRequest(t, "GET", deviceBase+"/v1/workers/"+worker.ID, nil, headers)
			if res.status != 200 {
				t.Fatalf("get worker = %d %s\nlogs:\n%s", res.status, res.body, logs.String())
			}
			var current map[string]any
			if err := json.Unmarshal(res.body, &current); err != nil {
				t.Fatal(err)
			}
			last = current
			if current["status"] == want {
				return
			}
			time.Sleep(40 * time.Millisecond)
		}
		t.Fatalf("worker %s did not reach %s: %+v\nlogs:\n%s", worker.ID, want, last, logs.String())
	}
	waitWorker("running")

	_ = runNodeCLI(t, nodeBin, "qr", "-dataDir", dataDir)
	waitWorker("running")
	if res := httpRequest(t, "GET", deviceBase+"/healthz", nil, nil); res.status != 200 {
		t.Fatalf("health after qr during running worker = %d %s", res.status, res.body)
	}

	res = httpRequest(t, "POST", deviceBase+"/v1/workers/"+worker.ID+"/abort", map[string]any{
		"requestId": "qr-worker-abort",
	}, headers)
	if res.status != 200 {
		t.Fatalf("abort worker = %d %s", res.status, res.body)
	}
	waitWorker("cancelled")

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
	if _, err := os.Lstat(socketPath); !os.IsNotExist(err) {
		t.Fatalf("control socket remained after graceful shutdown: %v", err)
	}
	if err := freePortError(t, "127.0.0.1", devicePort); err != nil {
		t.Fatalf("device port leaked after shutdown: %v", err)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	out, err := exec.CommandContext(ctx, nodeBin, "qr", "-dataDir", dataDir).CombinedOutput()
	cancel()
	if err == nil {
		t.Fatalf("qr after shutdown succeeded: %s", out)
	}
	for _, want := range []string{"collab-node qr:", "not running", "collab-node serve"} {
		if !strings.Contains(string(out), want) {
			t.Fatalf("qr after shutdown output missing %q:\n%s", want, out)
		}
	}
}
