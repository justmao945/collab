package api

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func readResult(t *testing.T, root, rel string, offset, limit int) (any, *readError) {
	t.Helper()
	return readProjectFile(root, rel, offset, limit, 64, 10, 4096, 5)
}

func TestReadProjectFileDirectoryAndTraversalSafety(t *testing.T) {
	base := t.TempDir()
	root := filepath.Join(base, "project")
	outside := filepath.Join(base, "outside.txt")
	if err := os.MkdirAll(filepath.Join(root, "src", "nested"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(outside, []byte("secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "src", "a.txt"), []byte("hello\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "root.txt"), []byte("root file\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(root, "escape")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(root, "root.txt"), filepath.Join(root, "inside-link")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(root, "missing"), filepath.Join(root, "broken")); err != nil {
		t.Fatal(err)
	}

	res, rerr := readResult(t, root, "", 0, 0)
	if rerr != nil {
		t.Fatalf("root read: %v", rerr)
	}
	dir, ok := res.(directoryResult)
	if !ok || dir.Kind != "directory" {
		t.Fatalf("root result = %#v", res)
	}
	// Entries are sorted; symlinks report directory:false. Max entries is 5.
	if len(dir.Entries) != 5 {
		t.Fatalf("entries = %+v", dir.Entries)
	}
	for i := 1; i < len(dir.Entries); i++ {
		if dir.Entries[i-1].Name >= dir.Entries[i].Name {
			t.Fatalf("entries not sorted: %+v", dir.Entries)
		}
	}
	for _, e := range dir.Entries {
		if e.Name == "escape" && e.Directory {
			t.Fatalf("symlink reported directory: %+v", e)
		}
	}
	// Offset paging works.
	res, rerr = readResult(t, root, ".", 5, 100)
	if rerr != nil {
		t.Fatalf("paged read: %v", rerr)
	}
	if got := res.(directoryResult).Entries; len(got) != 0 {
		t.Fatalf("offset beyond entries = %+v", got)
	}

	for _, bad := range []string{"../outside.txt", "src/../../outside.txt", "/etc/passwd", "escape", "broken"} {
		if _, rerr := readResult(t, root, bad, 0, 0); rerr == nil || rerr.Code != "path_outside_root" || rerr.Status != 403 {
			t.Fatalf("path %q err = %+v", bad, rerr)
		}
	}
	res, rerr = readResult(t, root, "inside-link", 0, 0)
	if rerr != nil {
		t.Fatalf("inside symlink: %v", rerr)
	}
	if got := res.(fileResult); got.Content != "root file\n" || got.Truncated {
		t.Fatalf("inside symlink content = %+v", got)
	}
	if _, rerr := readResult(t, root, "does-not-exist", 0, 0); rerr == nil || rerr.Status != 404 || rerr.Code != "not_found" {
		t.Fatalf("missing err = %+v", rerr)
	}
}

func TestReadProjectFileCapsAndText(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "binary.bin"), []byte{0, 1, 2, 'a'}, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "invalid.txt"), []byte{0xff, 0xfe, 'a'}, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "large.txt"), []byte(strings.Repeat("a", 5000)), 0o600); err != nil {
		t.Fatal(err)
	}
	var lines []string
	for i := 0; i < 20; i++ {
		lines = append(lines, "line-"+strings.Repeat("x", i%3)+"\n")
	}
	if err := os.WriteFile(filepath.Join(root, "lines.txt"), []byte(strings.Join(lines, "")), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "utf8.txt"), []byte("héllo wörld\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	if _, rerr := readResult(t, root, "binary.bin", 0, 0); rerr == nil || rerr.Status != 415 || rerr.Code != "not_text" {
		t.Fatalf("binary err = %+v", rerr)
	}
	if _, rerr := readResult(t, root, "invalid.txt", 0, 0); rerr == nil || rerr.Status != 415 {
		t.Fatalf("invalid utf8 err = %+v", rerr)
	}
	if _, rerr := readResult(t, root, "large.txt", 0, 0); rerr == nil || rerr.Status != 413 || rerr.Code != "file_too_large" {
		t.Fatalf("large err = %+v", rerr)
	}
	res, rerr := readResult(t, root, "lines.txt", 2, 3)
	if rerr != nil {
		t.Fatalf("lines: %v", rerr)
	}
	got := res.(fileResult)
	if !got.Truncated || got.Content != lines[2]+lines[3]+lines[4] {
		t.Fatalf("lines result = %q truncated=%v", got.Content, got.Truncated)
	}
	res, rerr = readResult(t, root, "lines.txt", 18, 10)
	if rerr != nil {
		t.Fatalf("tail lines: %v", rerr)
	}
	if got := res.(fileResult); got.Truncated || got.Content != lines[18]+lines[19] {
		t.Fatalf("tail result = %q truncated=%v", got.Content, got.Truncated)
	}
	res, rerr = readResult(t, root, "lines.txt", 100, 10)
	if rerr != nil {
		t.Fatalf("offset beyond lines: %v", rerr)
	}
	if got := res.(fileResult); got.Content != "" || got.Truncated {
		t.Fatalf("offset beyond = %+v", got)
	}
	// Byte cap truncates at a UTF-8 boundary.
	res, rerr = readProjectFile(root, "utf8.txt", 0, 10, 4, 10, 4096, 5)
	if rerr != nil {
		t.Fatalf("utf8 cap: %v", rerr)
	}
	if got := res.(fileResult); got.Content != "hél" || !got.Truncated {
		t.Fatalf("utf8 cap result = %q truncated=%v", got.Content, got.Truncated)
	}
	if _, rerr := readResult(t, root, "lines.txt", -1, 0); rerr == nil || rerr.Status != 400 {
		t.Fatalf("negative offset err = %+v", rerr)
	}
}

func TestPairingPayloadAndRedaction(t *testing.T) {
	view, err := buildPairingView("short-code", time.Unix(1800000000, 0).UTC(), "http://example.test:7443", "Server")
	if err != nil {
		t.Fatal(err)
	}
	if view.Payload.V != 1 || view.Payload.Origin != "http://example.test:7443" || view.Payload.Code != "short-code" ||
		view.Payload.Name != "Server" {
		t.Fatalf("payload = %+v", view.Payload)
	}
	if !strings.HasPrefix(view.QRPNGDataURL, "data:image/png;base64,") {
		t.Fatal("missing QR PNG data URL")
	}
	wantQR := `{"v":1,"origin":"http://example.test:7443","code":"short-code","name":"Server"}`
	if view.QRPayload != wantQR {
		t.Fatalf("qrPayload = %s want %s", view.QRPayload, wantQR)
	}
	if strings.Contains(view.QRPayload, "spki") || strings.Contains(view.QRPayload, "https://") {
		t.Fatalf("qrPayload contains stale TLS contract: %s", view.QRPayload)
	}
	redacted := redactString("Authorization: Bearer abc.def.ghi api_key=supersecret sk-1234567890abcdef")
	if strings.Contains(redacted, "abc.def.ghi") || strings.Contains(redacted, "supersecret") || strings.Contains(redacted, "sk-1234567890abcdef") {
		t.Fatalf("redaction failed: %q", redacted)
	}
	if redacted := redactString("normal log line"); redacted != "normal log line" {
		t.Fatalf("normal line changed: %q", redacted)
	}
}
