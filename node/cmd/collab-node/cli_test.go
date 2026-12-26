package main

import (
	"bytes"
	"strings"
	"testing"
)

func runCLI(t *testing.T, args ...string) (int, string, string) {
	t.Helper()
	var stdout, stderr bytes.Buffer
	code := run(args, &stdout, &stderr)
	return code, stdout.String(), stderr.String()
}

func TestCLIUsageAndErrors(t *testing.T) {
	tests := []struct {
		name     string
		args     []string
		wantCode int
		wantOut  []string
		wantErr  []string
	}{
		{
			name:     "no command",
			args:     nil,
			wantCode: 2,
			wantErr:  []string{"command is required", "collab-node serve", "collab-node qr"},
		},
		{
			name:     "legacy implicit serve rejected",
			args:     []string{"-dataDir", "."},
			wantCode: 2,
			wantErr:  []string{`unknown command "-dataDir"`},
		},
		{
			name:     "unknown command",
			args:     []string{"bogus"},
			wantCode: 2,
			wantErr:  []string{`unknown command "bogus"`},
		},
		{
			name:     "help",
			args:     []string{"help"},
			wantCode: 0,
			wantOut:  []string{"Usage:", "collab-node serve", "collab-node qr"},
		},
		{
			name:     "version",
			args:     []string{"-version"},
			wantCode: 0,
			wantOut:  []string{"collab-node 0.1.0\n"},
		},
		{
			name:     "double dash version",
			args:     []string{"--version"},
			wantCode: 0,
			wantOut:  []string{"collab-node 0.1.0\n"},
		},
		{
			name:     "old serve flag alias rejected",
			args:     []string{"serve", "-data-dir", "x"},
			wantCode: 2,
			wantErr:  []string{"flag provided but not defined"},
		},
		{
			name:     "serve extra args",
			args:     []string{"serve", "extra"},
			wantCode: 2,
			wantErr:  []string{"unexpected arguments: extra"},
		},
		{
			name:     "qr bad flag",
			args:     []string{"qr", "-listen", "127.0.0.1:1"},
			wantCode: 2,
			wantErr:  []string{"flag provided but not defined"},
		},
		{
			name:     "qr extra args",
			args:     []string{"qr", "extra"},
			wantCode: 2,
			wantErr:  []string{"unexpected arguments: extra"},
		},
		{
			name:     "serve help",
			args:     []string{"serve", "-h"},
			wantCode: 0,
			wantErr:  []string{"Usage: collab-node serve"},
		},
		{
			name:     "qr help",
			args:     []string{"qr", "-h"},
			wantCode: 0,
			wantErr:  []string{"Usage: collab-node qr"},
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			code, stdout, stderr := runCLI(t, tt.args...)
			if code != tt.wantCode {
				t.Fatalf("exit code = %d, want %d\nstdout:\n%s\nstderr:\n%s", code, tt.wantCode, stdout, stderr)
			}
			for _, want := range tt.wantOut {
				if !strings.Contains(stdout, want) {
					t.Fatalf("stdout missing %q:\n%s", want, stdout)
				}
			}
			for _, want := range tt.wantErr {
				if !strings.Contains(stderr, want) {
					t.Fatalf("stderr missing %q:\n%s", want, stderr)
				}
			}
		})
	}
}

func TestQRWithoutRunningNode(t *testing.T) {
	dataDir := t.TempDir()
	code, stdout, stderr := runCLI(t, "qr", "-dataDir", dataDir)
	if code != 1 {
		t.Fatalf("exit code = %d, want 1\nstdout:\n%s\nstderr:\n%s", code, stdout, stderr)
	}
	if stdout != "" {
		t.Fatalf("qr without running Node wrote stdout: %q", stdout)
	}
	for _, want := range []string{"collab-node qr:", "not running", "collab-node serve"} {
		if !strings.Contains(stderr, want) {
			t.Fatalf("stderr missing %q:\n%s", want, stderr)
		}
	}
}
