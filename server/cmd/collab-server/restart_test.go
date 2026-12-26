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

func TestSingleBinaryRestartReconcilesActiveWorkerWithoutReplay(t *testing.T) {
	if testing.Short() {
		t.Skip("binary restart test skipped in -short mode")
	}
	base := t.TempDir()
	fakeBin := filepath.Join(base, "fakeomp")
	if out, err := exec.Command("go", "build", "-o", fakeBin, "../../testdata/fakeomp").CombinedOutput(); err != nil {
		t.Fatalf("build fake omp: %v\n%s", err, out)
	}
	serverBin := filepath.Join(base, "collab-server")
	if out, err := exec.Command("go", "build", "-o", serverBin, ".").CombinedOutput(); err != nil {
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
	if err := os.MkdirAll(project, 0o755); err != nil {
		t.Fatal(err)
	}
	adminToken := "restart-admin-token-0123456789abcdef"
	cfg := map[string]any{
		"name": "restart server", "listen": fmt.Sprintf("127.0.0.1:%d", port), "publicOrigin": origin,
		"dataDir": filepath.Join(base, "data"), "ompPath": fakeBin,
		"admin":    map[string]any{"mode": "token", "token": adminToken},
		"projects": []any{map[string]any{"id": "demo", "name": "Demo", "root": project, "allowWrite": true, "maxWorkers": 2}},
		"models":   []any{map[string]any{"alias": "m1", "name": "Model One", "provider": "fake", "modelId": "model-1", "efforts": []string{"low"}, "defaultEffort": "low", "maxToolPolicy": "read_write"}},
		"limits":   map[string]any{"startTimeoutSeconds": 10, "commandTimeoutSeconds": 5, "abortGraceSeconds": 2, "parkGraceSeconds": 1},
	}
	rawCfg, _ := json.MarshalIndent(cfg, "", "  ")
	cfgPath := filepath.Join(base, "server.json")
	if err := os.WriteFile(cfgPath, rawCfg, 0o600); err != nil {
		t.Fatal(err)
	}
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}, Timeout: 10 * time.Second}
	do := func(method, path string, body any, headers map[string]string) (int, []byte) {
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
		return resp.StatusCode, b
	}
	startServer := func() (*exec.Cmd, *bytes.Buffer) {
		var logs bytes.Buffer
		cmd := exec.Command(serverBin, "-config", cfgPath)
		cmd.Stdout = &logs
		cmd.Stderr = &logs
		if err := cmd.Start(); err != nil {
			t.Fatalf("start server: %v", err)
		}
		deadline := time.Now().Add(15 * time.Second)
		for time.Now().Before(deadline) {
			resp, err := client.Get(origin + "/healthz")
			if err == nil {
				resp.Body.Close()
				if resp.StatusCode == 200 {
					return cmd, &logs
				}
			}
			time.Sleep(100 * time.Millisecond)
		}
		_ = cmd.Process.Kill()
		t.Fatalf("server did not become healthy\nlogs:\n%s", logs.String())
		return nil, nil
	}
	stopGracefully := func(cmd *exec.Cmd) {
		if cmd == nil || cmd.Process == nil {
			return
		}
		_ = cmd.Process.Signal(syscall.SIGTERM)
		done := make(chan error, 1)
		go func() { done <- cmd.Wait() }()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			_ = cmd.Process.Kill()
			<-done
		}
	}

	cmd, _ := startServer()
	adminHeaders := map[string]string{"X-Collab-Admin": "1", "Authorization": "Bearer " + adminToken}
	status, raw := do("POST", "/admin/api/pairing", nil, adminHeaders)
	if status != 201 {
		t.Fatalf("pairing = %d %s", status, raw)
	}
	var view struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(raw, &view); err != nil {
		t.Fatal(err)
	}
	status, raw = do("POST", "/v1/pair", map[string]string{"code": view.Code, "deviceName": "phone"}, nil)
	if status != 200 {
		t.Fatalf("pair = %d %s", status, raw)
	}
	var paired struct {
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil {
		t.Fatal(err)
	}
	devHeaders := map[string]string{"Authorization": "Bearer " + paired.DeviceToken}
	status, raw = do("POST", "/v1/profiles", map[string]any{
		"name": "P", "slug": "p", "modelAlias": "m1", "toolPolicy": "read_only",
	}, devHeaders)
	if status != 201 {
		t.Fatalf("profile = %d %s", status, raw)
	}
	var profile struct {
		ID string `json:"id"`
	}
	if err := json.Unmarshal(raw, &profile); err != nil {
		t.Fatal(err)
	}
	mkWorker := func(reqID, brief string) string {
		status, raw := do("POST", "/v1/workers", map[string]any{
			"requestId": reqID, "projectId": "demo", "profileId": profile.ID, "brief": brief,
		}, devHeaders)
		if status != 201 {
			t.Fatalf("worker create = %d %s", status, raw)
		}
		var wk struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(raw, &wk); err != nil {
			t.Fatal(err)
		}
		return wk.ID
	}
	getWorker := func(id string) map[string]any {
		status, raw := do("GET", "/v1/workers/"+id, nil, devHeaders)
		if status != 200 {
			t.Fatalf("worker get = %d %s", status, raw)
		}
		var wk map[string]any
		if err := json.Unmarshal(raw, &wk); err != nil {
			t.Fatal(err)
		}
		return wk
	}
	waitStatus := func(id, want string) map[string]any {
		deadline := time.Now().Add(8 * time.Second)
		for time.Now().Before(deadline) {
			wk := getWorker(id)
			if wk["status"] == want {
				return wk
			}
			time.Sleep(40 * time.Millisecond)
		}
		t.Fatalf("worker %s did not reach %s", id, want)
		return nil
	}

	idleID := mkWorker("idle-1", "normal idle task")
	idle := waitStatus(idleID, "idle")
	if idle["result"] != "Result for: normal idle task" {
		t.Fatalf("idle result = %+v", idle)
	}
	activeID := mkWorker("active-1", "WAIT_ABORT stuck turn")
	waitStatus(activeID, "running")

	// Simulate a hard server crash while the worker is mid-turn.
	if err := cmd.Process.Signal(syscall.SIGKILL); err != nil {
		t.Fatal(err)
	}
	_ = cmd.Wait()
	// Give the orphaned fake omp process time to observe stdin EOF and exit,
	// then restart the same binary on the same data directory.
	time.Sleep(150 * time.Millisecond)
	cmd2, logs2 := startServer()
	defer stopGracefully(cmd2)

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
}
