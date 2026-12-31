package tools

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// editSpec is one old/new replacement in an atomic multi-edit.
type editSpec struct {
	OldText string `json:"oldText"`
	NewText string `json:"newText"`
}

const maxMultiEdits = 50

// applyMultiEdit applies every edit to content in order. Each oldText must
// match exactly once at its step; any failure leaves the input untouched
// because the caller only writes the returned content after full success.
func applyMultiEdit(content string, edits []editSpec, maxBytes int) (string, error) {
	if len(edits) == 0 {
		return content, errors.New("edits must not be empty")
	}
	if len(edits) > maxMultiEdits {
		return content, fmt.Errorf("edits exceed the %d edit limit", maxMultiEdits)
	}
	next := content
	for i, edit := range edits {
		if edit.OldText == "" {
			return content, fmt.Errorf("edit %d oldText must not be empty", i+1)
		}
		if len(edit.OldText) > maxBytes || len(edit.NewText) > maxBytes {
			return content, fmt.Errorf("edit %d exceeds the content limit", i+1)
		}
		count := strings.Count(next, edit.OldText)
		if count == 0 {
			return content, fmt.Errorf("edit %d oldText was not found", i+1)
		}
		if count > 1 {
			return content, fmt.Errorf("edit %d oldText matches %d locations; it must match exactly once", i+1, count)
		}
		next = strings.Replace(next, edit.OldText, edit.NewText, 1)
		if len(next) > maxBytes {
			return content, errors.New("resulting file exceeds the write limit")
		}
	}
	return next, nil
}

func isGitPath(name string) bool {
	for _, part := range strings.Split(filepath.ToSlash(name), "/") {
		if part == ".git" {
			return true
		}
	}
	return false
}

func (r *Registry) runRename(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path    string `json:"path"`
		NewPath string `json:"newPath"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	from, err := cleanRelative(args.Path, false)
	if err != nil {
		return failure(err)
	}
	to, err := cleanRelative(args.NewPath, false)
	if err != nil {
		return failure(err)
	}
	if isGitPath(from) || isGitPath(to) {
		return failure(errors.New("refusing to rename .git paths"))
	}
	if from == to {
		return failure(errors.New("source and destination are the same path"))
	}
	info, err := r.root.Lstat(from)
	if err != nil {
		return failure(err)
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return failure(errors.New("refusing to rename a symlink"))
	}
	if _, err := r.root.Lstat(to); err == nil {
		return failure(errors.New("destination already exists"))
	} else if !isNotExist(err) {
		return failure(err)
	}
	if err := r.root.Rename(filepath.FromSlash(from), filepath.FromSlash(to)); err != nil {
		return failure(err)
	}
	renamed := true
	fromDir := filepath.ToSlash(filepath.Dir(from))
	toDir := filepath.ToSlash(filepath.Dir(to))
	if err := r.syncParentDir(fromDir); err != nil {
		return mutationFailure(fmt.Errorf("rename parent sync failed: %w", err), renamed)
	}
	if toDir != fromDir {
		if err := r.syncParentDir(toDir); err != nil {
			return mutationFailure(fmt.Errorf("rename parent sync failed: %w", err), renamed)
		}
	}
	return success(map[string]any{
		"path": filepath.ToSlash(from), "newPath": filepath.ToSlash(to), "renamed": true,
	}, Outcome{ChangedPaths: []string{filepath.ToSlash(from), filepath.ToSlash(to)}})
}

func (r *Registry) runDelete(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Path string `json:"path"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	name, err := cleanRelative(args.Path, false)
	if err != nil {
		return failure(err)
	}
	if name == "." {
		return failure(errors.New("cannot delete the project root"))
	}
	if isGitPath(name) {
		return failure(errors.New("refusing to delete .git paths"))
	}
	info, err := r.root.Lstat(name)
	if err != nil {
		return failure(err)
	}
	if info.IsDir() {
		entries, readErr := r.root.Open(name)
		if readErr != nil {
			return failure(readErr)
		}
		batch, _ := entries.ReadDir(1)
		_ = entries.Close()
		if len(batch) > 0 {
			return failure(errors.New("directory is not empty"))
		}
	}
	if err := r.root.Remove(filepath.FromSlash(name)); err != nil {
		return failure(err)
	}
	parent := filepath.ToSlash(filepath.Dir(name))
	if err := r.syncParentDir(parent); err != nil {
		return mutationFailure(fmt.Errorf("delete parent sync failed: %w", err), true)
	}
	return success(map[string]any{
		"path": filepath.ToSlash(name), "deleted": true,
	}, Outcome{ChangedPaths: []string{filepath.ToSlash(name)}})
}
