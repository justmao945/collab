package main

import (
	"bytes"
	"encoding/base64"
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

func runCLI(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	code := run(args, &stdout, &stderr)
	return code, stdout.String(), stderr.String()
}

func validSecretFile(t *testing.T, dir string, secret []byte) string {
	t.Helper()
	path := filepath.Join(dir, "secret")
	raw := append([]byte(base64.StdEncoding.EncodeToString(secret)), '\n')
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestCLIUsageHelpVersionAndErrors(t *testing.T) {
	cases := []struct {
		name    string
		args    []string
		code    int
		wantOut []string
		wantErr []string
	}{
		{"help", []string{"help"}, 0, []string{"Usage:", "collab-relay -listen", "-secret-file"}, nil},
		{"dash h", []string{"-h"}, 0, []string{"Usage:"}, nil},
		{"double dash help", []string{"--help"}, 0, []string{"Usage:"}, nil},
		{"version", []string{"-version"}, 0, []string{"collab-relay 0.1.0\n"}, nil},
		{"double dash version", []string{"--version"}, 0, []string{"collab-relay 0.1.0\n"}, nil},
		{"unknown flag", []string{"-bogus"}, 2, nil, []string{"flag provided but not defined"}},
		{"missing secret", []string{"-listen", "127.0.0.1:0"}, 2, nil, []string{"-secret-file is required"}},
		{"extra args", []string{"-secret-file", "x", "extra"}, 2, nil, []string{"unexpected arguments: extra"}},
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

func TestLoadRelaySecretStrict(t *testing.T) {
	dir := t.TempDir()
	secret := bytes.Repeat([]byte{7}, 32)
	good := validSecretFile(t, dir, secret)
	got, err := loadRelaySecret(good)
	if err != nil || !bytes.Equal(got, secret) {
		t.Fatalf("valid secret = %d err=%v", len(got), err)
	}
	// Missing file/flag.
	if _, err := loadRelaySecret(filepath.Join(dir, "missing")); err == nil {
		t.Fatal("missing secret file accepted")
	}
	if _, err := loadRelaySecret(""); err == nil {
		t.Fatal("empty secret path accepted")
	}
	// Bad encodings and lengths.
	cases := []struct {
		name string
		data []byte
		mode os.FileMode
		sym  bool
		want string
	}{
		{"empty", []byte(""), 0o600, false, "invalid size"},
		{"bad base64", []byte("!!!!"), 0o600, false, "base64"},
		{"unpadded", []byte(strings.TrimRight(base64.StdEncoding.EncodeToString(secret), "=")), 0o600, false, "base64"},
		{"short", []byte(base64.StdEncoding.EncodeToString(make([]byte, 31))), 0o600, false, "32 bytes"},
		{"long", []byte(base64.StdEncoding.EncodeToString(make([]byte, 33))), 0o600, false, "32 bytes"},
		{"internal whitespace", []byte(base64.StdEncoding.EncodeToString(secret[:16]) + " " + base64.StdEncoding.EncodeToString(secret[16:])), 0o600, false, "base64"},
		{"group readable", []byte(base64.StdEncoding.EncodeToString(secret)), 0o640, false, "chmod 600"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "secret")
			if err := os.WriteFile(path, tc.data, tc.mode); err != nil {
				t.Fatal(err)
			}
			if err := os.Chmod(path, tc.mode); err != nil {
				t.Fatal(err)
			}
			_, err := loadRelaySecret(path)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("loadRelaySecret err = %v, want containing %q", err, tc.want)
			}
		})
	}
	// Symlink rejected.
	link := filepath.Join(dir, "link")
	if err := os.Symlink(good, link); err != nil {
		t.Fatal(err)
	}
	if _, err := loadRelaySecret(link); err == nil || !strings.Contains(err.Error(), "symlink") {
		t.Fatalf("symlink secret err = %v", err)
	}
	// Wrong size secret is reported through run as exit code 1.
	badPath := filepath.Join(dir, "short")
	if err := os.WriteFile(badPath, []byte(base64.StdEncoding.EncodeToString(make([]byte, 31))), 0o600); err != nil {
		t.Fatal(err)
	}
	if code, _, errOut := runCLI(t, "-secret-file", badPath); code != 1 || !strings.Contains(errOut, "32 bytes") {
		t.Fatalf("run bad secret = code=%d err=%q", code, errOut)
	}
}

func TestRelayBinaryHealthAndGracefulShutdown(t *testing.T) {
	if testing.Short() {
		t.Skip("binary test skipped in -short mode")
	}
	bin := filepath.Join(t.TempDir(), "collab-relay")
	if out, err := exec.Command("go", "build", "-o", bin, ".").CombinedOutput(); err != nil {
		t.Fatalf("build collab-relay: %v\n%s", err, out)
	}
	secret := bytes.Repeat([]byte{9}, 32)
	secretFile := validSecretFile(t, t.TempDir(), secret)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	_ = ln.Close()
	var logs bytes.Buffer
	cmd := exec.Command(bin, "-listen", addr, "-secret-file", secretFile)
	cmd.Stdout = &logs
	cmd.Stderr = &logs
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	deadline := time.Now().Add(8 * time.Second)
	healthy := false
	for time.Now().Before(deadline) {
		resp, err := (&http.Client{Timeout: time.Second}).Get("http://" + addr + "/healthz")
		if err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == 200 {
				healthy = true
				break
			}
		}
		select {
		case err := <-waitCh:
			t.Fatalf("relay exited early: %v\n%s", err, logs.String())
		default:
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !healthy {
		_ = cmd.Process.Kill()
		t.Fatalf("relay did not become healthy\n%s", logs.String())
	}
	if strings.Contains(logs.String(), string(secret)) || strings.Contains(logs.String(), base64.StdEncoding.EncodeToString(secret)) {
		t.Fatalf("relay logs leaked secret:\n%s", logs.String())
	}
	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-waitCh:
		if err != nil {
			t.Fatalf("relay shutdown: %v\n%s", err, logs.String())
		}
	case <-time.After(8 * time.Second):
		_ = cmd.Process.Kill()
		t.Fatalf("relay did not shut down\n%s", logs.String())
	}
	ln2, err := net.Listen("tcp", addr)
	if err != nil {
		t.Fatalf("port leaked after shutdown: %v", err)
	}
	_ = ln2.Close()
}
