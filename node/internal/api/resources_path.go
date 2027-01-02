package api

import (
	"errors"
	"os"
	"path/filepath"
	"strings"

	"collab/node/internal/config"
)

type resolvedResourceTarget struct {
	baseRoot string
	rel      string
	name     string
	mime     string
	size     int64
	modNano  int64
}

// resolveResourceTarget resolves a listed file or one of its subresources
// strictly beneath baseRoot. baseRel is the listed file's slash path relative
// to baseRoot; subPath, when non-empty, is resolved relative to baseRel's
// directory. Errors never include resolved absolute paths.
func resolveResourceTarget(baseRoot, dataDir string, workspace bool, baseRel, subPath string) (resolvedResourceTarget, *readError) {
	if baseRoot == "" || !filepath.IsAbs(baseRoot) {
		return resolvedResourceTarget{}, &readError{404, "resource_not_found", "resource not found"}
	}
	baseRoot = filepath.Clean(baseRoot)
	baseRelOS := filepath.FromSlash(baseRel)
	cleanBase := filepath.Clean(baseRelOS)
	if cleanBase != baseRelOS || cleanBase == "." || filepath.IsAbs(cleanBase) || relEscapes(cleanBase) {
		return resolvedResourceTarget{}, &readError{404, "resource_not_found", "resource not found"}
	}
	basePath := filepath.Join(baseRoot, baseRelOS)
	joined := basePath
	if subPath != "" {
		if strings.ContainsRune(subPath, 0) {
			return resolvedResourceTarget{}, &readError{400, "invalid_request", "subresource path is invalid"}
		}
		if strings.HasPrefix(subPath, "/") || strings.HasPrefix(subPath, "\\") || strings.HasPrefix(subPath, ":") {
			return resolvedResourceTarget{}, &readError{403, "path_outside_root", "subresource path must be relative"}
		}
		if ext := strings.ToLower(filepath.Ext(filepath.FromSlash(subPath))); !subresourceAllowedExts[ext] {
			return resolvedResourceTarget{}, &readError{400, "unsupported_subresource", "subresource type is not supported"}
		}
		joined = filepath.Join(filepath.Dir(basePath), filepath.FromSlash(subPath))
	}
	relBase, err := filepath.Rel(baseRoot, joined)
	if err != nil || filepath.IsAbs(relBase) || relEscapes(relBase) || relBase == "." {
		return resolvedResourceTarget{}, &readError{403, "path_outside_root", "resource path escapes its allowed root"}
	}
	resolved, err := filepath.EvalSymlinks(joined)
	if err != nil {
		if info, lerr := os.Lstat(joined); lerr == nil && info.Mode()&os.ModeSymlink != 0 {
			return resolvedResourceTarget{}, &readError{403, "path_outside_root", "resource path cannot be resolved safely"}
		}
		if errors.Is(err, os.ErrNotExist) {
			return resolvedResourceTarget{}, &readError{404, "resource_not_found", "resource not found"}
		}
		return resolvedResourceTarget{}, &readError{404, "resource_not_found", "resource not found"}
	}
	resolved = filepath.Clean(resolved)
	insideRel, err := filepath.Rel(baseRoot, resolved)
	if err != nil || filepath.IsAbs(insideRel) || relEscapes(insideRel) || insideRel == "." {
		return resolvedResourceTarget{}, &readError{403, "path_outside_root", "resource path escapes its allowed root"}
	}
	if workspace && config.PathsOverlap(resolved, filepath.Clean(dataDir)) {
		return resolvedResourceTarget{}, &readError{403, "path_outside_root", "resource resolves into Node runtime data"}
	}
	if subPath != "" {
		if ext := strings.ToLower(filepath.Ext(resolved)); !subresourceAllowedExts[ext] {
			return resolvedResourceTarget{}, &readError{400, "unsupported_subresource", "subresource type is not supported"}
		}
	}
	info, err := os.Stat(resolved)
	if err != nil {
		return resolvedResourceTarget{}, &readError{404, "resource_not_found", "resource not found"}
	}
	if !info.Mode().IsRegular() {
		return resolvedResourceTarget{}, &readError{400, "invalid_request", "resource is not a regular file"}
	}
	if info.Size() < 0 || info.Size() > maxResourceFileBytes {
		return resolvedResourceTarget{}, &readError{400, "invalid_request", "resource exceeds the 32 MiB limit"}
	}
	name := filepath.Base(filepath.FromSlash(baseRel))
	if subPath != "" {
		name = filepath.Base(filepath.FromSlash(subPath))
	}
	return resolvedResourceTarget{
		baseRoot: baseRoot,
		rel:      insideRel,
		name:     name,
		mime:     mimeForExt(strings.ToLower(filepath.Ext(resolved))),
		size:     info.Size(),
		modNano:  info.ModTime().UnixNano(),
	}, nil
}
