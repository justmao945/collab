package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"collab/node/internal/channel"
)

type testDescriptor struct {
	Endpoints []struct {
		Type string `json:"type"`
		URL  string `json:"url"`
	} `json:"endpoints"`
	Listen           string `json:"listen"`
	QRPayload        string `json:"qrPayload"`
	PairingExpiresAt string `json:"pairingExpiresAt"`
	NodeID           string `json:"nodeId"`
	NodeName         string `json:"nodeName"`
	ProjectID        string `json:"projectId"`
	ProjectRoot      string `json:"projectRoot"`
	ProfileID        string `json:"profileId"`
	ModelAlias       string `json:"modelAlias"`
	DataDir          string `json:"dataDir"`
	FakeProvider     bool   `json:"fakeProvider"`
}

type testQRPayload struct {
	V         int    `json:"v"`
	NodeID    string `json:"nodeId"`
	Name      string `json:"name"`
	Key       string `json:"key"`
	Code      string `json:"code"`
	Endpoints []struct {
		Type string `json:"type"`
		URL  string `json:"url"`
	} `json:"endpoints"`
}

func waitReadyFile(t *testing.T, path string, waitCh chan error, logs *bytes.Buffer) []byte {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for time.Now().Before(deadline) {
		raw, err := os.ReadFile(path)
		if err == nil && len(raw) > 0 {
			return raw
		}
		select {
		case err := <-waitCh:
			t.Fatalf("fixture exited before ready: %v\nlogs:\n%s", err, logs.String())
		default:
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("fixture did not write ready file\nlogs:\n%s", logs.String())
	return nil
}

func TestFixtureServesSealedChannelAndReadyDescriptor(t *testing.T) {
	bin := filepath.Join(t.TempDir(), "collab-node-fixture")
	if out, err := exec.Command("go", "build", "-o", bin, ".").CombinedOutput(); err != nil {
		t.Fatalf("build fixture: %v\n%s", err, out)
	}
	readyFile := filepath.Join(t.TempDir(), "ready.json")
	var logs bytes.Buffer
	cmd := exec.Command(bin, "-ready-file", readyFile, "-listen-host", "127.0.0.1", "-name", "fixture channel node")
	cmd.Stdout = &logs
	cmd.Stderr = &logs
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	stopped := false
	t.Cleanup(func() {
		if !stopped && cmd.Process != nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	})
	rawDesc := waitReadyFile(t, readyFile, waitCh, &logs)
	if strings.Contains(string(rawDesc), `"origin"`) {
		t.Fatalf("ready descriptor still advertises origin:\n%s", rawDesc)
	}
	var desc testDescriptor
	if err := json.Unmarshal(rawDesc, &desc); err != nil {
		t.Fatalf("decode descriptor: %v\n%s", err, rawDesc)
	}
	if desc.NodeID == "" || desc.NodeName != "fixture channel node" || desc.ProjectID != "fixture" ||
		desc.ProfileID != "good" || desc.ModelAlias != defaultModelAlias || !desc.FakeProvider ||
		desc.Listen == "" || desc.PairingExpiresAt == "" || desc.DataDir == "" {
		t.Fatalf("descriptor = %+v", desc)
	}
	if len(desc.Endpoints) != 1 || desc.Endpoints[0].Type != "lan" || desc.Endpoints[0].URL != "ws://"+desc.Listen {
		t.Fatalf("descriptor endpoints = %+v", desc.Endpoints)
	}
	var payload testQRPayload
	if err := json.Unmarshal([]byte(desc.QRPayload), &payload); err != nil {
		t.Fatalf("decode qrPayload: %v", err)
	}
	key, err := base64.StdEncoding.DecodeString(payload.Key)
	if err != nil || len(key) != 32 {
		t.Fatalf("qrPayload key = %d bytes err=%v", len(key), err)
	}
	if payload.V != 2 || payload.NodeID != desc.NodeID || payload.Name != desc.NodeName || payload.Code == "" ||
		len(payload.Endpoints) != 1 || payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != desc.Endpoints[0].URL {
		t.Fatalf("qrPayload = %+v", payload)
	}
	info, err := os.Stat(readyFile)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("ready file stat=%v err=%v", info, err)
	}

	// Plain health probe and plaintext /v1 rejection remain on the listener.
	resp, err := (&http.Client{Timeout: 2 * time.Second}).Get("http://" + desc.Listen + "/healthz")
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("healthz resp=%v err=%v", resp, err)
	}
	healthBody, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if !strings.Contains(string(healthBody), `"status":"ok"`) || !strings.Contains(string(healthBody), `"version":"0.1.0"`) {
		t.Fatalf("healthz body = %s", healthBody)
	}
	v1Resp, err := (&http.Client{Timeout: 2 * time.Second}).Get("http://" + desc.Listen + "/v1/node")
	if err != nil {
		t.Fatal(err)
	}
	_ = v1Resp.Body.Close()
	if v1Resp.StatusCode != http.StatusNotFound {
		t.Fatalf("plaintext /v1/node status = %d", v1Resp.StatusCode)
	}

	// The fixture listener completes the sealed handshake and serves the API.
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	client, err := channel.Dial(ctx, desc.Endpoints[0].URL, desc.NodeID, key, channel.WithPingInterval(0))
	if err != nil {
		t.Fatalf("sealed channel dial: %v\nlogs:\n%s", err, logs.String())
	}
	defer client.Close()
	if client.NodeName() != "fixture channel node" || client.Version() != "0.1.0" {
		t.Fatalf("welcome = %q %q", client.NodeName(), client.Version())
	}
	pairBody, _ := json.Marshal(map[string]string{
		"nodeId": desc.NodeID, "code": payload.Code, "deviceName": "fixture phone",
	})
	status, _, body, err := client.Do(ctx, channel.Request{
		Method: "POST", Path: "/v1/pair",
		Headers: map[string]string{"Content-Type": "application/json"}, Body: pairBody,
	})
	if err != nil || status != 200 {
		t.Fatalf("pair over sealed channel = %d %s err=%v", status, body, err)
	}
	var paired struct {
		NodeID      string `json:"nodeId"`
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(body, &paired); err != nil || paired.NodeID != desc.NodeID || paired.DeviceToken == "" {
		t.Fatalf("pair response = %s err=%v", body, err)
	}
	status, _, body, err = client.Do(ctx, channel.Request{
		Method: "GET", Path: "/v1/node",
		Headers: map[string]string{"Authorization": "Bearer " + paired.DeviceToken},
	})
	if err != nil || status != 200 {
		t.Fatalf("GET /v1/node = %d %s err=%v", status, body, err)
	}
	var nodePayload map[string]any
	if err := json.Unmarshal(body, &nodePayload); err != nil || len(nodePayload) != 4 || nodePayload["nodeId"] != desc.NodeID {
		t.Fatalf("node payload = %s", body)
	}

	status, _, body, err = client.Do(ctx, channel.Request{
		Method: "GET", Path: "/v1/agents",
		Headers: map[string]string{"Authorization": "Bearer " + paired.DeviceToken},
	})
	if err != nil || status != 200 {
		t.Fatalf("GET /v1/agents = %d %s err=%v", status, body, err)
	}
	if strings.Contains(string(body), `"prompt"`) {
		t.Fatalf("agents list exposed prompt: %s", body)
	}
	var catalog struct {
		Agents []map[string]any `json:"agents"`
	}
	if err := json.Unmarshal(body, &catalog); err != nil || len(catalog.Agents) != 6 {
		t.Fatalf("agents payload = %s err=%v", body, err)
	}
	wantIDs := []string{"small", "omp-small", "good", "omp-good", "slow", "omp-slow"}
	for i, wantID := range wantIDs {
		a := catalog.Agents[i]
		if a["id"] != wantID || a["revision"] != float64(2) {
			t.Fatalf("agent[%d] = %v, want id %s", i, a, wantID)
		}
		if a["executor"] == "builtin" && a["configured"] != true {
			t.Fatalf("builtin agent %v not configured: %v", a["id"], a)
		}
	}

	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-waitCh:
		stopped = true
		if err != nil {
			t.Fatalf("fixture shutdown: %v\nlogs:\n%s", err, logs.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatalf("fixture did not shut down\nlogs:\n%s", logs.String())
	}
}
