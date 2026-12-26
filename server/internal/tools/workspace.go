package tools

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"unicode/utf8"
)

func cleanRelative(raw string, allowEmpty bool) (string, error) {
	if strings.ContainsRune(raw, 0) {
		return "", errors.New("path contains NUL")
	}
	raw = strings.TrimSpace(raw)
	if raw == "" {
		if allowEmpty {
			return ".", nil
		}
		return "", errors.New("path is required")
	}
	raw = filepath.FromSlash(raw)
	if filepath.IsAbs(raw) || filepath.VolumeName(raw) != "" {
		return "", errors.New("absolute paths are not allowed; use a project-relative path")
	}
	clean := filepath.Clean(raw)
	if clean == ".." || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return "", errors.New("path escapes the project root")
	}
	if !allowEmpty && clean == "." {
		return "", errors.New("a file path is required")
	}
	return clean, nil
}

func isNotExist(err error) bool { return errors.Is(err, fs.ErrNotExist) }

func (r *Registry) readFileLimited(name string, maxBytes int64) ([]byte, error) {
	info, err := r.root.Stat(name)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, errors.New("only regular files can be read")
	}
	if info.Size() > maxBytes {
		return nil, fmt.Errorf("file exceeds the %d byte limit", maxBytes)
	}
	f, err := r.root.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxBytes {
		return nil, fmt.Errorf("file exceeds the %d byte limit", maxBytes)
	}
	return data, nil
}

func validateText(data []byte) error {
	if strings.IndexByte(string(data), 0) >= 0 {
		return errors.New("file is binary (contains NUL)")
	}
	if !utf8.Valid(data) {
		return errors.New("file is not valid UTF-8 text")
	}
	return nil
}

func truncateUTF8Bytes(s string, max int) (string, bool) {
	if len(s) <= max {
		return s, false
	}
	if max <= 0 {
		return "", true
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut], true
}

func (r *Registry) atomicWrite(name string, data []byte, perm fs.FileMode) error {
	dir := path.Dir(filepath.ToSlash(name))
	var tmpName string
	var f *os.File
	for range 8 {
		var nonce [8]byte
		if _, err := rand.Read(nonce[:]); err != nil {
			return err
		}
		base := ".collab-tmp-" + hex.EncodeToString(nonce[:])
		if dir == "." {
			tmpName = base
		} else {
			tmpName = path.Join(dir, base)
		}
		var err error
		f, err = r.root.OpenFile(filepath.FromSlash(tmpName), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if err == nil {
			break
		}
		if !errors.Is(err, fs.ErrExist) {
			return err
		}
	}
	if f == nil {
		return errors.New("could not allocate a temporary file")
	}
	cleanup := true
	defer func() {
		_ = f.Close()
		if cleanup {
			_ = r.root.Remove(filepath.FromSlash(tmpName))
		}
	}()
	if _, err := f.Write(data); err != nil {
		return err
	}
	if err := f.Sync(); err != nil {
		return err
	}
	if err := f.Chmod(perm); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	// Reject replacing a final symlink, even one pointing within the root.
	if info, err := r.root.Lstat(name); err == nil {
		if info.Mode()&os.ModeSymlink != 0 {
			return errors.New("refusing to replace a symlink destination")
		}
		if info.IsDir() {
			return errors.New("destination is a directory")
		}
	} else if !isNotExist(err) {
		return err
	}
	if err := r.root.Rename(filepath.FromSlash(tmpName), name); err != nil {
		return err
	}
	cleanup = false
	return nil
}
