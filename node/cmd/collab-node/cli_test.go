package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/node/internal/config"
)

func runCLI(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	code := run(args, &stdout, &stderr)
	return code, stdout.String(), stderr.String()
}

func TestCLIUsageErrorsAndRemovedFlags(t *testing.T) {
	cases := []struct {
		name    string
		args    []string
		code    int
		wantOut []string
		wantErr []string
	}{
		{"no command", nil, 2, nil, []string{"command is required", "collab-node serve", "collab-node qr"}},
		{"legacy implicit serve", []string{"-dataDir", "."}, 2, nil, []string{`unknown command "-dataDir"`}},
		{"unknown command", []string{"bogus"}, 2, nil, []string{`unknown command "bogus"`}},
		{"help", []string{"help"}, 0, []string{"Usage:", "collab-node serve", "collab-node qr"}, nil},
		{"version", []string{"-version"}, 0, []string{"collab-node 0.1.0\n"}, nil},
		{"double dash version", []string{"--version"}, 0, []string{"collab-node 0.1.0\n"}, nil},
		{"serve old listen flag", []string{"serve", "-listen", "127.0.0.1:1"}, 2, nil, []string{"flag provided but not defined"}},
		{"serve old origin flag", []string{"serve", "-publicOrigin", "http://x"}, 2, nil, []string{"flag provided but not defined"}},
		{"serve old data-dir alias", []string{"serve", "-data-dir", "x"}, 2, nil, []string{"flag provided but not defined"}},
		{"serve extra args", []string{"serve", "extra"}, 2, nil, []string{"unexpected arguments: extra"}},
		{"qr old listen flag", []string{"qr", "-listen", "127.0.0.1:1"}, 2, nil, []string{"flag provided but not defined"}},
		{"qr extra args", []string{"qr", "extra"}, 2, nil, []string{"unexpected arguments: extra"}},
		{"serve help", []string{"serve", "-h"}, 0, nil, []string{"Usage: collab-node serve"}},
		{"qr help", []string{"qr", "-h"}, 0, nil, []string{"Usage: collab-node qr"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			code, out, errOut := runCLI(t, tc.args...)
			if code != tc.code {
				t.Fatalf("code=%d want=%d out=%s err=%s", code, tc.code, out, errOut)
			}
			for _, w := range tc.wantOut {
				if !strings.Contains(out, w) {
					t.Fatalf("stdout missing %q:\n%s", w, out)
				}
			}
			for _, w := range tc.wantErr {
				if !strings.Contains(errOut, w) {
					t.Fatalf("stderr missing %q:\n%s", w, errOut)
				}
			}
		})
	}
}

func TestQROfflineRequiresConfigAndWritesFreshLockedPairing(t *testing.T) {
	emptyDir := filepath.Join(t.TempDir(), "empty")
	code, out, errOut := runCLI(t, "qr", "-dataDir", emptyDir)
	if code != 1 || out != "" || !strings.Contains(errOut, "config.json") {
		t.Fatalf("qr without config = code=%d out=%q err=%q", code, out, errOut)
	}

	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data")
	writeTestConfigFile(t, dataDir, project, "127.0.0.1:7443", nil)
	code, out, errOut = runCLI(t, "qr", "-dataDir", dataDir)
	if code != 0 || errOut != "" {
		t.Fatalf("offline qr = code=%d out=%s err=%s", code, out, errOut)
	}
	for _, want := range []string{
		"Scan this QR with the Collab Android app.", "Pairing QR expires", "Endpoints:",
		"lan   ws://127.0.0.1:7443", "█",
	} {
		if !strings.Contains(out, want) {
			t.Fatalf("qr output missing %q:\n%s", want, out)
		}
	}
	for _, forbidden := range []string{"Press Enter", "fake-opencode-key", "http://127.0.0.1:7443"} {
		if strings.Contains(out, forbidden) {
			t.Fatalf("qr output contains %q:\n%s", forbidden, out)
		}
	}
	channelPath := filepath.Join(dataDir, "channel.json")
	chInfo, err := os.Stat(channelPath)
	if err != nil || chInfo.Mode().Perm() != 0o600 {
		t.Fatalf("channel.json stat=%v err=%v", chInfo, err)
	}
	channelBefore, _ := os.ReadFile(channelPath)
	info, err := os.Stat(filepath.Join(dataDir, "pairing.json"))
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("pairing.json stat=%v err=%v", info, err)
	}
	rawBefore, _ := os.ReadFile(filepath.Join(dataDir, "pairing.json"))
	if strings.Contains(string(rawBefore), "used\":false") == false {
		t.Fatalf("unexpected pairing file: %s", rawBefore)
	}
	if strings.Contains(string(rawBefore), "\"code\"") {
		t.Fatalf("pairing.json contains plaintext code: %s", rawBefore)
	}
	time.Sleep(5 * time.Millisecond)
	code, out2, errOut := runCLI(t, "qr", "-dataDir", dataDir)
	if code != 0 || errOut != "" || out2 == out {
		t.Fatalf("second qr did not produce fresh output: code=%d err=%s", code, errOut)
	}
	rawAfter, _ := os.ReadFile(filepath.Join(dataDir, "pairing.json"))
	if string(rawBefore) == string(rawAfter) {
		t.Fatal("fresh qr did not rewrite pairing.json")
	}
	if raw, _ := os.ReadFile(channelPath); string(raw) != string(channelBefore) {
		t.Fatal("qr rewrote channel.json")
	}
}

func TestQRIncludesRelayEndpointAndFailsClosedOnMissingChannel(t *testing.T) {
	base := t.TempDir()
	project := writeTestProject(t, base)
	dataDir := filepath.Join(base, "data-relay")
	relaySecret := relaySecretB64()
	writeTestConfigRelay(t, dataDir, project, "127.0.0.1:7443", nil, &config.RelayConfig{
		URL: "ws://relay.example:7444", Secret: relaySecret,
	})
	code, out, errOut := runCLI(t, "qr", "-dataDir", dataDir)
	if code != 0 || errOut != "" {
		t.Fatalf("relay qr = code=%d out=%s err=%s", code, out, errOut)
	}
	for _, want := range []string{"Endpoints:", "lan   ws://127.0.0.1:7443", "relay ws://relay.example:7444"} {
		if !strings.Contains(out, want) {
			t.Fatalf("relay qr output missing %q:\n%s", want, out)
		}
	}
	if strings.Contains(out, relaySecret) {
		t.Fatalf("relay qr output leaked relay secret:\n%s", out)
	}

	// Missing channel.json with existing devices.json fails closed and asks
	// the operator to delete pairing state to re-pair.
	failDir := filepath.Join(base, "data-fail")
	writeTestConfigFile(t, failDir, project, "127.0.0.1:7443", nil)
	if err := os.WriteFile(filepath.Join(failDir, "devices.json"), []byte(`{"version":1,"nodeId":"x","devices":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	code, out, errOut = runCLI(t, "qr", "-dataDir", failDir)
	if code != 1 || out != "" || !strings.Contains(errOut, "delete devices.json and tasks") || !strings.Contains(errOut, "re-pair") {
		t.Fatalf("missing channel qr = code=%d out=%q err=%q", code, out, errOut)
	}
	if _, err := os.Stat(filepath.Join(failDir, "channel.json")); !os.IsNotExist(err) {
		t.Fatalf("qr created channel.json despite devices.json: %v", err)
	}
}
