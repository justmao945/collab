package tools

import (
	"bytes"
	"container/heap"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"sort"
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

func (r *Registry) ioContextError(ctx context.Context, operation string) error {
	if ctx == nil {
		return nil
	}
	if err := ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			return fmt.Errorf("%s timed out", operation)
		}
		return err
	}
	return nil
}

func (r *Registry) callIOHook(ctx context.Context, operation string) error {
	if err := r.ioContextError(ctx, operation); err != nil {
		return err
	}
	if r.testIOHook != nil {
		r.testIOHook(ctx, operation)
	}
	return r.ioContextError(ctx, operation)
}

func (r *Registry) readFileLimited(ctx context.Context, name string, maxBytes int64) ([]byte, error) {
	if err := r.ioContextError(ctx, "read"); err != nil {
		return nil, err
	}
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
	var data []byte
	if info.Size() > 0 && info.Size() <= maxBytes {
		data = make([]byte, 0, int(info.Size()))
	}
	buf := make([]byte, 32<<10)
	for {
		if err := r.callIOHook(ctx, "read"); err != nil {
			return nil, err
		}
		n, readErr := f.Read(buf)
		if n > 0 {
			if int64(len(data))+int64(n) > maxBytes {
				return nil, fmt.Errorf("file exceeds the %d byte limit", maxBytes)
			}
			data = append(data, buf[:n]...)
		}
		if readErr != nil {
			if errors.Is(readErr, io.EOF) {
				return data, nil
			}
			if err := r.ioContextError(ctx, "read"); err != nil {
				return nil, err
			}
			return nil, readErr
		}
	}
}

type dirEntryMaxHeap []fs.DirEntry

func (h dirEntryMaxHeap) Len() int           { return len(h) }
func (h dirEntryMaxHeap) Less(i, j int) bool { return h[i].Name() > h[j].Name() }
func (h dirEntryMaxHeap) Swap(i, j int)      { h[i], h[j] = h[j], h[i] }
func (h *dirEntryMaxHeap) Push(x any)        { *h = append(*h, x.(fs.DirEntry)) }
func (h *dirEntryMaxHeap) Pop() any {
	old := *h
	n := len(old)
	item := old[n-1]
	*h = old[:n-1]
	return item
}

// readDirectoryLimited reads a directory in bounded chunks, retaining only the
// lexicographically first limit entries so memory and work stay bounded even
// for huge directories.
func (r *Registry) readDirectoryLimited(ctx context.Context, f *os.File, limit int) ([]fs.DirEntry, bool, error) {
	if limit <= 0 {
		if err := r.callIOHook(ctx, "list"); err != nil {
			return nil, false, err
		}
		batch, err := f.ReadDir(1)
		if err != nil && !errors.Is(err, io.EOF) {
			return nil, false, err
		}
		return nil, len(batch) > 0, nil
	}
	kept := dirEntryMaxHeap{}
	heap.Init(&kept)
	total := 0
	for {
		if err := r.callIOHook(ctx, "list"); err != nil {
			return nil, false, err
		}
		batch, err := f.ReadDir(256)
		if len(batch) == 0 && err == nil {
			break
		}
		total += len(batch)
		for _, entry := range batch {
			if limit == 0 {
				continue
			}
			if len(kept) < limit {
				heap.Push(&kept, entry)
				continue
			}
			if entry.Name() < kept[0].Name() {
				kept[0] = entry
				heap.Fix(&kept, 0)
			}
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				break
			}
			if ioErr := r.ioContextError(ctx, "list"); ioErr != nil {
				return nil, false, ioErr
			}
			return nil, false, err
		}
	}
	sort.Slice(kept, func(i, j int) bool { return kept[i].Name() < kept[j].Name() })
	return kept, total > limit, nil
}

func validateText(data []byte) error {
	if bytes.IndexByte(data, 0) >= 0 {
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

func (r *Registry) atomicWrite(name string, data []byte, perm fs.FileMode) (renamed bool, err error) {
	dir := path.Dir(filepath.ToSlash(name))
	var tmpName string
	var f *os.File
	for range 8 {
		var nonce [8]byte
		if _, err := rand.Read(nonce[:]); err != nil {
			return false, err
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
			return false, err
		}
	}
	if f == nil {
		return false, errors.New("could not allocate a temporary file")
	}
	cleanup := true
	defer func() {
		_ = f.Close()
		if cleanup {
			_ = r.root.Remove(filepath.FromSlash(tmpName))
		}
	}()
	if _, err := f.Write(data); err != nil {
		return false, err
	}
	if err := f.Chmod(perm); err != nil {
		return false, err
	}
	if err := f.Sync(); err != nil {
		return false, err
	}
	if err := f.Close(); err != nil {
		return false, err
	}
	// Reject replacing a final symlink, even one pointing within the root.
	if info, err := r.root.Lstat(name); err == nil {
		if info.Mode()&os.ModeSymlink != 0 {
			return false, errors.New("refusing to replace a symlink destination")
		}
		if info.IsDir() {
			return false, errors.New("destination is a directory")
		}
	} else if !isNotExist(err) {
		return false, err
	}
	if err := r.root.Rename(filepath.FromSlash(tmpName), name); err != nil {
		return false, err
	}
	cleanup = false
	if err := r.syncParentDir(dir); err != nil {
		return true, err
	}
	return true, nil
}

// SetTestSyncDir installs the test-only directory-fsync seam. It is intended
// only for deterministic tests of post-rename durability handling.
func (r *Registry) SetTestSyncDir(fn func(string) error) { r.testSyncDir = fn }

func (r *Registry) syncParentDir(dir string) error {
	if r.testSyncDir != nil {
		if err := r.testSyncDir(dir); err != nil {
			return err
		}
	}
	d, err := r.root.Open(filepath.FromSlash(dir))
	if err != nil {
		return err
	}
	defer d.Close()
	info, err := d.Stat()
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return errors.New("write parent is not a directory")
	}
	return d.Sync()
}
