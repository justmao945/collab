// Package artifacts owns per-Worker deliverables directories under the Node
// data directory and the prompt guidance that points Workers at them.
package artifacts

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

const (
	artifactsDirName = "artifacts"
	dirMode          = 0o700
)

// ValidWorkerID reports whether workerID can safely name one deliverables
// directory beneath artifacts/. It rejects empty IDs, ".", "..", path
// separators, and NUL.
func ValidWorkerID(workerID string) bool {
	if workerID == "" || workerID == "." || workerID == ".." {
		return false
	}
	for i := range len(workerID) {
		switch workerID[i] {
		case '/', '\\', 0:
			return false
		}
	}
	return true
}

// Dir returns the deliverables directory for one Worker. It returns "" when
// canonicalDataDir or workerID is unusable.
func Dir(canonicalDataDir, workerID string) string {
	base := strings.TrimSpace(canonicalDataDir)
	if base == "" || !ValidWorkerID(workerID) {
		return ""
	}
	return filepath.Join(filepath.Clean(base), artifactsDirName, workerID)
}

// EnsureDir creates the artifacts parent and the Worker deliverables directory
// as real 0700 directories, refusing symlinks and non-directories. It returns
// the clean absolute path.
func EnsureDir(canonicalDataDir, workerID string) (string, error) {
	if !ValidWorkerID(workerID) {
		return "", errors.New("worker id is not safe for an artifacts directory")
	}
	base := strings.TrimSpace(canonicalDataDir)
	if base == "" || !filepath.IsAbs(base) {
		return "", errors.New("dataDir is unavailable for artifacts")
	}
	base = filepath.Clean(base)
	parent := filepath.Join(base, artifactsDirName)
	if err := ensureRealDir(parent); err != nil {
		return "", err
	}
	dir := filepath.Join(parent, workerID)
	if err := ensureRealDir(dir); err != nil {
		return "", err
	}
	resolved, err := filepath.EvalSymlinks(dir)
	if err != nil {
		return "", fmt.Errorf("resolve artifacts directory: %w", err)
	}
	if filepath.Clean(resolved) != dir {
		return "", errors.New("artifacts directory resolves outside dataDir")
	}
	return dir, nil
}

func ensureRealDir(dir string) error {
	name := filepath.Base(dir)
	info, err := os.Lstat(dir)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("inspect %s: %w", name, err)
		}
		if err := os.Mkdir(dir, dirMode); err != nil && !errors.Is(err, os.ErrExist) {
			return fmt.Errorf("create %s: %w", name, err)
		}
		info, err = os.Lstat(dir)
		if err != nil {
			return fmt.Errorf("inspect %s: %w", name, err)
		}
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("%s must be a real directory", name)
	}
	if err := os.Chmod(dir, dirMode); err != nil {
		return fmt.Errorf("%s permissions: %w", name, err)
	}
	return nil
}

// PromptNote returns concise deliverables guidance for a prepared directory.
// An empty dir yields "".
func PromptNote(dir string) string {
	dir = strings.TrimSpace(dir)
	if dir == "" {
		return ""
	}
	return "## Deliverables for the user's phone\n\n" +
		"Deliverables the user views on their phone (final images, PDFs, reports, and HTML pages with assets) MUST be saved or copied into this directory: " + dir + " (also exported to bash as COLLAB_ARTIFACTS_DIR). " +
		"For multi-file web pages, keep the HTML page, CSS, JavaScript, and images together with relative paths. " +
		"Do not put source-code edits or scratch/temporary files there."
}
