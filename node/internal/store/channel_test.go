package store

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"collab/node/internal/config"
)

func TestChannelKeyCreatedStrictAndStable(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	path := filepath.Join(env.dir, "channel.json")
	info, err := os.Stat(path)
	if err != nil {
		t.Fatalf("channel.json missing after Open: %v", err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("channel.json mode = %v", info.Mode().Perm())
	}
	if leftover, _ := filepath.Glob(filepath.Join(env.dir, ".tmp-channel.json-*")); len(leftover) != 0 {
		t.Fatalf("channel temp files remain: %v", leftover)
	}
	key, err := env.st.ChannelKey()
	if err != nil || len(key) != 32 {
		t.Fatalf("ChannelKey = %d err=%v", len(key), err)
	}
	raw, _ := os.ReadFile(path)
	var state map[string]any
	if err := json.Unmarshal(raw, &state); err != nil {
		t.Fatal(err)
	}
	if len(state) != 2 || state["version"].(float64) != 1 || state["key"] != base64.StdEncoding.EncodeToString(key) {
		t.Fatalf("channel.json = %s", raw)
	}
	// Never rewritten across reopen/qr.
	st2 := env.reopen()
	key2, err := st2.ChannelKey()
	if err != nil || string(key2) != string(key) {
		t.Fatalf("channel key changed across reopen: %v", err)
	}
	before, _ := os.Stat(path)
	if _, err := GeneratePairing(env.dir); err != nil {
		t.Fatal(err)
	}
	after, _ := os.Stat(path)
	if !os.SameFile(before, after) {
		t.Fatal("qr replaced channel.json")
	}
	// Concurrent creators converge on one key.
	freshDir := filepath.Join(t.TempDir(), "fresh")
	if err := os.MkdirAll(freshDir, 0o700); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	keys := make([][]byte, 2)
	errs := make([]error, 2)
	for i := range 2 {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			keys[i], errs[i] = LoadOrCreateChannelKey(freshDir)
		}(i)
	}
	wg.Wait()
	if errs[0] != nil || errs[1] != nil || len(keys[0]) != 32 || string(keys[0]) != string(keys[1]) {
		t.Fatalf("concurrent create keys = %d/%d errs=%v", len(keys[0]), len(keys[1]), errs)
	}
}

func TestChannelKeyValidationFailClosed(t *testing.T) {
	validKey := base64.StdEncoding.EncodeToString(append([]byte{1}, make([]byte, 31)...))
	cases := []struct {
		name  string
		write func(t *testing.T, path string)
		want  string
	}{
		{"unknown field", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":1,"key":"`+validKey+`","extra":true}`)
		}, "channel.json"},
		{"trailing data", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":1,"key":"`+validKey+`"} {}`)
		}, "channel.json"},
		{"wrong version", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":2,"key":"`+validKey+`"}`)
		}, "version"},
		{"short key", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":1,"key":"`+base64.StdEncoding.EncodeToString(make([]byte, 31))+`"}`)
		}, "32 bytes"},
		{"unpadded key", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":1,"key":"`+strings.TrimRight(validKey, "=")+`"}`)
		}, "32 bytes"},
		{"empty file", func(t *testing.T, path string) {
			writeRaw(t, path, "")
		}, "channel.json"},
		{"wrong mode", func(t *testing.T, path string) {
			writeRaw(t, path, `{"version":1,"key":"`+validKey+`"}`)
			if err := os.Chmod(path, 0o644); err != nil {
				t.Fatal(err)
			}
		}, "0600"},
		{"symlink", func(t *testing.T, path string) {
			_ = os.Remove(path)
			target := filepath.Join(t.TempDir(), "target.json")
			writeRaw(t, target, `{"version":1,"key":"`+validKey+`"}`)
			if err := os.Symlink(target, path); err != nil {
				t.Fatal(err)
			}
		}, "symlink"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dir, err := os.MkdirTemp("", "collab-channel-test-*")
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { _ = os.RemoveAll(dir) })
			if err := os.Chmod(dir, 0o700); err != nil {
				t.Fatal(err)
			}
			path := filepath.Join(dir, "channel.json")
			tc.write(t, path)
			if _, err := LoadOrCreateChannelKey(dir); err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("LoadOrCreateChannelKey err = %v, want containing %q", err, tc.want)
			}
		})
	}
}

func TestChannelKeyMissingWithPairingStateFailsClosed(t *testing.T) {
	// devices.json present without channel.json.
	base := t.TempDir()
	dataDir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(project, 0o700); err != nil {
		t.Fatal(err)
	}
	writeTestConfig(t, dataDir, project, "127.0.0.1:7443", nil)
	if err := os.WriteFile(filepath.Join(dataDir, "devices.json"), []byte(`{"version":1,"nodeId":"test-node-id","devices":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadOrCreateChannelKey(dataDir); err == nil ||
		!strings.Contains(err.Error(), "delete devices.json and tasks") || !strings.Contains(err.Error(), "re-pair") {
		t.Fatalf("missing channel with devices.json err = %v", err)
	}
	if _, err := GeneratePairing(dataDir); err == nil {
		t.Fatal("qr created channel key while devices.json exists")
	}
	if _, err := Open(dataDir); err == nil {
		t.Fatal("store.Open accepted missing channel.json with devices.json")
	}
	if _, err := os.Stat(filepath.Join(dataDir, "channel.json")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("channel.json was created despite fail-closed: %v", err)
	}

	// Task JSONL present without channel.json.
	dataDir2 := filepath.Join(base, "data2")
	if err := os.MkdirAll(filepath.Join(dataDir2, "tasks"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir2, "tasks", "w1.jsonl"), []byte("{}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadOrCreateChannelKey(dataDir2); err == nil || !strings.Contains(err.Error(), "delete devices.json and tasks") {
		t.Fatalf("missing channel with task jsonl err = %v", err)
	}
	// pairing.json alone is ephemeral and does not block creation.
	dataDir3 := filepath.Join(base, "data3")
	if err := os.MkdirAll(dataDir3, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir3, "pairing.json"), []byte(`{}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if key, err := LoadOrCreateChannelKey(dataDir3); err != nil || len(key) != 32 {
		t.Fatalf("channel creation with pairing.json only = %d err=%v", len(key), err)
	}
}

func TestPairingPayloadRelayEndpoints(t *testing.T) {
	base := t.TempDir()
	dataDir := filepath.Join(base, "data")
	project := filepath.Join(base, "project")
	if err := os.MkdirAll(project, 0o700); err != nil {
		t.Fatal(err)
	}
	secret := base64.StdEncoding.EncodeToString(make([]byte, 32))
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		t.Fatal(err)
	}
	cfg := config.NodeConfig{
		Version: config.NodeConfigVersion, NodeID: "test-node-id", NodeName: "relay node",
		Listen: "127.0.0.1:7443", Projects: []config.ProjectConfig{{ID: "proj", Root: project}},
		ProviderKeys: map[string]string{},
		Relay:        &config.RelayConfig{URL: "ws://relay.example:7444", Secret: secret},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		t.Fatal(err)
	}
	rawCfg, _ := json.MarshalIndent(cfg, "", "  ")
	if err := os.WriteFile(filepath.Join(dataDir, "config.json"), append(rawCfg, '\n'), 0o600); err != nil {
		t.Fatal(err)
	}
	out, err := GeneratePairing(dataDir)
	if err != nil {
		t.Fatal(err)
	}
	var payload struct {
		V         int               `json:"v"`
		Key       string            `json:"key"`
		Endpoints []PairingEndpoint `json:"endpoints"`
	}
	if err := json.Unmarshal([]byte(out.Payload), &payload); err != nil {
		t.Fatal(err)
	}
	if payload.V != 2 || len(payload.Endpoints) != 2 ||
		payload.Endpoints[0] != (PairingEndpoint{Type: "lan", URL: "ws://127.0.0.1:7443"}) ||
		payload.Endpoints[1] != (PairingEndpoint{Type: "relay", URL: "ws://relay.example:7444"}) {
		t.Fatalf("payload endpoints = %+v", payload.Endpoints)
	}
	if len(out.Endpoints) != len(payload.Endpoints) || out.Endpoints[0].Type != "lan" || out.Endpoints[1].Type != "relay" {
		t.Fatalf("PairingOutput endpoints = %+v", out.Endpoints)
	}
	// Payload does not contain the relay secret.
	if strings.Contains(out.Payload, secret) {
		t.Fatal("pairing payload leaked relay secret")
	}
}

func writeRaw(t *testing.T, path, content string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
}
