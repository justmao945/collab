package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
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
	for _, want := range []string{"Scan this QR with the Collab Android app on the same LAN.", "Pairing QR expires", "█"} {
		if !strings.Contains(out, want) {
			t.Fatalf("qr output missing %q:\n%s", want, out)
		}
	}
	if strings.Contains(out, "Press Enter") {
		t.Fatalf("qr output advertised refresh input:\n%s", out)
	}
	info, err := os.Stat(filepath.Join(dataDir, "pairing.json"))
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("pairing.json stat=%v err=%v", info, err)
	}
	rawBefore, _ := os.ReadFile(filepath.Join(dataDir, "pairing.json"))
	if strings.Contains(string(rawBefore), "code\":\"") && strings.Contains(string(rawBefore), "used\":false") == false {
		t.Fatalf("unexpected pairing file: %s", rawBefore)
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
}
