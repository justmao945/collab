package artifacts

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestValidWorkerIDAndDir(t *testing.T) {
	dataDir := t.TempDir()
	for _, tc := range []struct {
		id string
		ok bool
	}{
		{"worker-1", true},
		{"a.b_c", true},
		{"", false},
		{".", false},
		{"..", false},
		{"a/b", false},
		{"a\\b", false},
		{"a\x00b", false},
	} {
		if got := ValidWorkerID(tc.id); got != tc.ok {
			t.Fatalf("ValidWorkerID(%q) = %v, want %v", tc.id, got, tc.ok)
		}
		dir := Dir(dataDir, tc.id)
		if tc.ok {
			if want := filepath.Join(dataDir, "artifacts", tc.id); dir != want {
				t.Fatalf("Dir(%q) = %q, want %q", tc.id, dir, want)
			}
		} else if dir != "" {
			t.Fatalf("Dir(%q) = %q, want empty", tc.id, dir)
		}
	}
}

func TestEnsureDirCreatesPrivateRealDirectories(t *testing.T) {
	dataDir := t.TempDir()
	dir, err := EnsureDir(dataDir, "worker-1")
	if err != nil {
		t.Fatal(err)
	}
	want := filepath.Join(dataDir, "artifacts", "worker-1")
	if dir != want {
		t.Fatalf("EnsureDir = %q, want %q", dir, want)
	}
	for _, p := range []string{filepath.Join(dataDir, "artifacts"), dir} {
		info, err := os.Lstat(p)
		if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			t.Fatalf("directory %q: info=%v err=%v", p, info, err)
		}
		if info.Mode().Perm() != 0o700 {
			t.Fatalf("directory %q mode = %o, want 700", p, info.Mode().Perm())
		}
	}
}

func TestEnsureDirRefusesSymlinkAndNonDir(t *testing.T) {
	dataDir := t.TempDir()
	target := t.TempDir()
	if err := os.Symlink(target, filepath.Join(dataDir, "artifacts")); err != nil {
		t.Fatal(err)
	}
	if _, err := EnsureDir(dataDir, "worker-1"); err == nil {
		t.Fatal("EnsureDir followed symlinked artifacts parent")
	}

	dataDir2 := t.TempDir()
	if err := os.Mkdir(filepath.Join(dataDir2, "artifacts"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir2, "artifacts", "worker-2"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := EnsureDir(dataDir2, "worker-2"); err == nil {
		t.Fatal("EnsureDir accepted a regular file as the worker directory")
	}

	if _, err := EnsureDir(dataDir2, "../escape"); err == nil {
		t.Fatal("EnsureDir accepted an unsafe worker id")
	}
}

func TestPromptNote(t *testing.T) {
	if got := PromptNote("   "); got != "" {
		t.Fatalf("PromptNote(blank) = %q", got)
	}
	note := PromptNote("/data/artifacts/w1")
	for _, want := range []string{"/data/artifacts/w1", "COLLAB_ARTIFACTS_DIR", "HTML", "CSS", "scratch"} {
		if !strings.Contains(note, want) {
			t.Fatalf("PromptNote missing %q: %s", want, note)
		}
	}
}
