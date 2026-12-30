package store

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

func ensureDataDir(dataDir string) (string, error) {
	abs, err := filepath.Abs(dataDir)
	if err != nil {
		return "", fmt.Errorf("dataDir: %w", err)
	}
	abs = filepath.Clean(abs)
	if err := os.MkdirAll(abs, dirMode); err != nil {
		return "", fmt.Errorf("create dataDir: %w", err)
	}
	if err := os.Chmod(abs, dirMode); err != nil {
		return "", fmt.Errorf("dataDir permissions: %w", err)
	}
	resolved, err := filepath.EvalSymlinks(abs)
	if err != nil {
		return "", fmt.Errorf("resolve dataDir: %w", err)
	}
	info, err := os.Stat(resolved)
	if err != nil || !info.IsDir() {
		return "", errors.New("dataDir is not a directory")
	}
	return filepath.Clean(resolved), nil
}

func rejectLegacyArtifacts(dataDir string) error {
	legacy := []string{"collab.db", "collab.db-wal", "collab.db-shm", "credentials.key", "provider_credentials.json"}
	for _, name := range legacy {
		if _, err := os.Lstat(filepath.Join(dataDir, name)); err == nil {
			return fmt.Errorf("legacy storage artifact %s found in dataDir; this Node stores files only and will not migrate or delete old data; back up the old directory and start with a fresh dataDir", name)
		} else if !errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("inspect legacy artifact %s: %w", name, err)
		}
	}
	return nil
}

// acquireNodeLock takes the persistent process-wide flock target in dataDir.
// The file is never renamed or deleted.
func acquireNodeLock(dataDir string) (*os.File, error) {
	path := filepath.Join(dataDir, nodeLockName)
	fd, err := syscall.Open(path, syscall.O_RDWR|syscall.O_CREAT|syscall.O_CLOEXEC|syscall.O_NOFOLLOW, taskFileMode)
	if err != nil {
		return nil, fmt.Errorf("open node.lock: %w", err)
	}
	f := os.NewFile(uintptr(fd), path)
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		f.Close()
		return nil, errors.New("node.lock must be a regular file")
	}
	if err := f.Chmod(taskFileMode); err != nil {
		f.Close()
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, fmt.Errorf("another collab-node process owns %s: %w", path, err)
	}
	return f, nil
}

func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

func tempPath(dir, prefix string) (string, error) {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return filepath.Join(dir, ".tmp-"+prefix+"-"+hex.EncodeToString(b[:])), nil
}

// atomicWriteFile writes a complete replacement snapshot via same-directory
// temp file + fsync + rename + directory fsync. Used only for devices.json.
func atomicWriteFile(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	if info, err := os.Lstat(path); err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
			return fmt.Errorf("%s must be a regular file", filepath.Base(path))
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	tmp, err := tempPath(dir, filepath.Base(path))
	if err != nil {
		return err
	}
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmp)
		}
	}()
	f, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, mode)
	if err != nil {
		return err
	}
	if err := f.Chmod(mode); err != nil {
		f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		return err
	}
	cleanup = false
	if err := syncDir(dir); err != nil {
		return err
	}
	return nil
}

func readBoundedFile(path string, max int64) ([]byte, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, errors.New("not a regular file")
	}
	data, err := io.ReadAll(io.LimitReader(f, max+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > max {
		return nil, errors.New("file exceeds size limit")
	}
	return data, nil
}

// ensureDataSubdir verifies that a direct child of dataDir is a real
// directory whose canonical path stays inside dataDir before callers clean,
// read, or write anything beneath it.
func ensureDataSubdir(dataDir, name string) (string, error) {
	path := filepath.Join(dataDir, name)
	info, err := os.Lstat(path)
	if err == nil {
		if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
			return "", fmt.Errorf("%s path must be a real directory", name)
		}
	} else if errors.Is(err, os.ErrNotExist) {
		if err := os.Mkdir(path, dirMode); err != nil {
			return "", fmt.Errorf("create %s dir: %w", name, err)
		}
	} else {
		return "", fmt.Errorf("%s path: %w", name, err)
	}
	info, err = os.Lstat(path)
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return "", fmt.Errorf("%s path must be a real directory", name)
	}
	resolved, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", fmt.Errorf("resolve %s path: %w", name, err)
	}
	if filepath.Clean(resolved) != filepath.Join(filepath.Clean(dataDir), name) {
		return "", fmt.Errorf("%s path resolves outside dataDir", name)
	}
	if err := os.Chmod(path, dirMode); err != nil {
		return "", fmt.Errorf("%s dir permissions: %w", name, err)
	}
	return path, nil
}

func cleanDataDirTemps(dataDir string) {
	entries, err := os.ReadDir(dataDir)
	if err != nil {
		return
	}
	for _, e := range entries {
		name := e.Name()
		if !strings.HasPrefix(name, ".config.tmp-") && !strings.HasPrefix(name, ".tmp-devices.json-") && !strings.HasPrefix(name, ".tmp-channel.json-") {
			continue
		}
		if e.IsDir() || e.Type()&os.ModeSymlink != 0 {
			continue
		}
		_ = os.Remove(filepath.Join(dataDir, name))
	}
}
