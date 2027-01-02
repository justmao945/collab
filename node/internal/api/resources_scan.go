package api

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"hash/fnv"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"collab/node/internal/artifacts"
	"collab/node/internal/config"
	"collab/node/internal/model"
)

const (
	maxResourceFileBytes = 32 << 20
	maxDeliverableItems  = 300
	maxDeliverableDepth  = 4
	maxDeliverableVisit  = 10000
	maxWorkspaceItems    = 1000
)

// webDependencyExts are deliverable bundle assets that remain fetchable as
// subresources but are not listed as deliverables themselves.
var webDependencyExts = map[string]bool{
	".css": true, ".js": true, ".mjs": true, ".cjs": true, ".map": true,
	".woff": true, ".woff2": true, ".ttf": true, ".otf": true, ".wasm": true,
}

// workspaceAllowedExts is the strict deliverable whitelist for Workspace files
// reported through ChangedPaths.
var workspaceAllowedExts = map[string]bool{
	".png": true, ".jpg": true, ".jpeg": true, ".webp": true, ".gif": true,
	".svg": true, ".html": true, ".htm": true, ".pdf": true, ".mp4": true,
	".md": true, ".txt": true, ".json": true,
}

// subresourceAllowedExts is the web-asset allowlist for `path` fetches
// relative to a listed HTML deliverable.
var subresourceAllowedExts = map[string]bool{
	".css": true, ".js": true, ".mjs": true, ".cjs": true, ".json": true,
	".html": true, ".htm": true, ".svg": true, ".png": true, ".jpg": true,
	".jpeg": true, ".gif": true, ".webp": true, ".ico": true, ".woff": true,
	".woff2": true, ".ttf": true, ".otf": true, ".wasm": true, ".txt": true,
	".mp4": true, ".webm": true,
}

var workspaceExcludedSegments = map[string]bool{
	"node_modules": true, "build": true, "dist": true, ".gradle": true, ".git": true,
}

type resourceEntry struct {
	resourceItem
	modNano int64
}

func sortResourceEntries(entries []resourceEntry) {
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].modNano != entries[j].modNano {
			return entries[i].modNano > entries[j].modNano
		}
		return entries[i].ID < entries[j].ID
	})
}

// resourceID derives the opaque, metadata-bound resource identifier. It is
// stable for one unchanged file version and never uses client-supplied paths.
func resourceID(workerID, origin, relPath string, sizeBytes, modNano int64) string {
	h := sha256.New()
	h.Write([]byte(workerID))
	h.Write([]byte{0})
	h.Write([]byte(origin))
	h.Write([]byte{0})
	h.Write([]byte(filepath.ToSlash(relPath)))
	h.Write([]byte{0})
	h.Write([]byte(strconv.FormatInt(sizeBytes, 10)))
	h.Write([]byte{0})
	h.Write([]byte(strconv.FormatInt(modNano, 10)))
	return hex.EncodeToString(h.Sum(nil))
}

func kindForExt(ext string) string {
	switch ext {
	case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg":
		return "image"
	case ".html", ".htm":
		return "web"
	case ".pdf":
		return "pdf"
	case ".mp4":
		return "video"
	case ".md", ".txt", ".json":
		return "text"
	default:
		return "other"
	}
}

func mimeForExt(ext string) string {
	switch ext {
	case ".png":
		return "image/png"
	case ".jpg", ".jpeg":
		return "image/jpeg"
	case ".webp":
		return "image/webp"
	case ".gif":
		return "image/gif"
	case ".svg":
		return "image/svg+xml"
	case ".ico":
		return "image/x-icon"
	case ".html", ".htm":
		return "text/html; charset=utf-8"
	case ".css":
		return "text/css; charset=utf-8"
	case ".js", ".mjs", ".cjs":
		return "text/javascript; charset=utf-8"
	case ".json", ".map":
		return "application/json"
	case ".pdf":
		return "application/pdf"
	case ".mp4":
		return "video/mp4"
	case ".webm":
		return "video/webm"
	case ".md":
		return "text/markdown; charset=utf-8"
	case ".txt":
		return "text/plain; charset=utf-8"
	case ".woff":
		return "font/woff"
	case ".woff2":
		return "font/woff2"
	case ".ttf":
		return "font/ttf"
	case ".otf":
		return "font/otf"
	case ".wasm":
		return "application/wasm"
	default:
		return "application/octet-stream"
	}
}

// deliverableScanRoot returns the Worker's real artifacts directory, or false
// when it is missing, a symlink, or outside dataDir.
func deliverableScanRoot(dataDir, workerID string) (string, bool) {
	dir := artifacts.Dir(dataDir, workerID)
	if dir == "" {
		return "", false
	}
	base := filepath.Join(filepath.Clean(dataDir), "artifacts")
	if !isRealDir(base) || !isRealDir(dir) {
		return "", false
	}
	resolved, err := filepath.EvalSymlinks(dir)
	if err != nil || filepath.Clean(resolved) != dir {
		return "", false
	}
	if !config.PathContains(filepath.Clean(dataDir), dir) {
		return "", false
	}
	return dir, true
}

func isRealDir(path string) bool {
	info, err := os.Lstat(path)
	return err == nil && info.Mode()&os.ModeSymlink == 0 && info.IsDir()
}

func scanWorkerResources(cache *resourceCache, dataDir, nodeID string, rec model.WorkerRecord, projectName, projectRoot string) []resourceEntry {
	out := scanDeliverableEntries(cache, dataDir, nodeID, rec, projectName)
	if projectRoot != "" {
		out = append(out, scanWorkspaceEntries(cache, dataDir, nodeID, rec, projectName, projectRoot)...)
	}
	sortResourceEntries(out)
	return out
}

func newResourceEntry(nodeID string, rec model.WorkerRecord, projectName, origin, relSlash string, size, modNano int64, sum string) resourceEntry {
	name := filepath.Base(filepath.FromSlash(relSlash))
	ext := strings.ToLower(filepath.Ext(name))
	return resourceEntry{
		resourceItem: resourceItem{
			ID:          resourceID(rec.ID, origin, relSlash, size, modNano),
			WorkerID:    rec.ID,
			WorkerTitle: rec.Title,
			ProjectID:   rec.ProjectID,
			ProjectName: projectName,
			NodeID:      nodeID,
			Name:        name,
			RelPath:     relSlash,
			Kind:        kindForExt(ext),
			Mime:        mimeForExt(ext),
			SizeBytes:   size,
			SHA256:      sum,
			ModifiedAt:  formatModTime(modNano),
			Origin:      origin,
		},
		modNano: modNano,
	}
}

func scanDeliverableEntries(cache *resourceCache, dataDir, nodeID string, rec model.WorkerRecord, projectName string) []resourceEntry {
	root, ok := deliverableScanRoot(dataDir, rec.ID)
	if !ok {
		return nil
	}
	osRoot, err := os.OpenRoot(root)
	if err != nil {
		return nil
	}
	defer osRoot.Close()
	var out []resourceEntry
	visited := 0
	var walk func(relDir string, depth int)
	walk = func(relDir string, depth int) {
		if visited >= maxDeliverableVisit {
			return
		}
		dirPath := root
		if relDir != "" {
			dirPath = filepath.Join(root, filepath.FromSlash(relDir))
		}
		entries, err := os.ReadDir(dirPath)
		if err != nil {
			return
		}
		for _, de := range entries {
			if visited >= maxDeliverableVisit {
				return
			}
			visited++
			name := de.Name()
			if strings.HasPrefix(name, ".") {
				continue
			}
			info, err := de.Info()
			if err != nil || info.Mode()&os.ModeSymlink != 0 {
				continue
			}
			if info.IsDir() {
				if depth+1 <= maxDeliverableDepth {
					child := name
					if relDir != "" {
						child = relDir + "/" + name
					}
					walk(child, depth+1)
				}
				continue
			}
			if !info.Mode().IsRegular() || info.Size() < 0 || info.Size() > maxResourceFileBytes {
				continue
			}
			ext := strings.ToLower(filepath.Ext(name))
			if webDependencyExts[ext] {
				continue
			}
			relSlash := name
			if relDir != "" {
				relSlash = relDir + "/" + name
			}
			rootRel := filepath.FromSlash(relSlash)
			modNano := info.ModTime().UnixNano()
			sum, ok := cache.fileSHA256(filepath.Join(root, rootRel), osRoot, rootRel, info.Size(), modNano)
			if !ok {
				continue
			}
			out = append(out, newResourceEntry(nodeID, rec, projectName, "deliverable", relSlash, info.Size(), modNano, sum))
		}
	}
	walk("", 0)
	sortResourceEntries(out)
	if len(out) > maxDeliverableItems {
		out = out[:maxDeliverableItems]
	}
	return out
}

// cleanWorkspaceRel normalizes one ChangedPaths entry for workspace scanning.
func cleanWorkspaceRel(raw string) (string, bool) {
	if raw == "" || strings.ContainsRune(raw, 0) {
		return "", false
	}
	clean := filepath.Clean(filepath.FromSlash(raw))
	if clean == "." || clean == ".." || filepath.IsAbs(clean) || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return "", false
	}
	return clean, true
}

func hasExcludedSegment(clean string) bool {
	for _, seg := range strings.Split(clean, string(filepath.Separator)) {
		if workspaceExcludedSegments[seg] {
			return true
		}
	}
	return false
}

func scanWorkspaceEntries(cache *resourceCache, dataDir, nodeID string, rec model.WorkerRecord, projectName, projectRoot string) []resourceEntry {
	if projectRoot == "" || config.PathsOverlap(projectRoot, dataDir) {
		return nil
	}
	if info, err := os.Stat(projectRoot); err != nil || !info.IsDir() {
		return nil
	}
	osRoot, err := os.OpenRoot(projectRoot)
	if err != nil {
		return nil
	}
	defer osRoot.Close()
	seen := make(map[string]bool, len(rec.ChangedPaths))
	out := make([]resourceEntry, 0, len(rec.ChangedPaths))
	for _, raw := range rec.ChangedPaths {
		clean, ok := cleanWorkspaceRel(raw)
		if !ok || seen[clean] {
			continue
		}
		seen[clean] = true
		ext := strings.ToLower(filepath.Ext(clean))
		if !workspaceAllowedExts[ext] || hasExcludedSegment(clean) {
			continue
		}
		joined := filepath.Join(projectRoot, clean)
		if rel, err := filepath.Rel(projectRoot, joined); err != nil || relEscapes(rel) {
			continue
		}
		resolved, err := filepath.EvalSymlinks(joined)
		if err != nil {
			continue
		}
		resolved = filepath.Clean(resolved)
		insideRel, err := filepath.Rel(projectRoot, resolved)
		if err != nil || relEscapes(insideRel) || insideRel == "." || filepath.IsAbs(insideRel) {
			continue
		}
		if config.PathsOverlap(resolved, dataDir) {
			continue
		}
		info, err := os.Stat(resolved)
		if err != nil || !info.Mode().IsRegular() || info.Size() < 0 || info.Size() > maxResourceFileBytes {
			continue
		}
		modNano := info.ModTime().UnixNano()
		sum, ok := cache.fileSHA256(resolved, osRoot, insideRel, info.Size(), modNano)
		if !ok {
			continue
		}
		out = append(out, newResourceEntry(nodeID, rec, projectName, "workspace", filepath.ToSlash(clean), info.Size(), modNano, sum))
	}
	sortResourceEntries(out)
	if len(out) > maxWorkspaceItems {
		out = out[:maxWorkspaceItems]
	}
	return out
}

func relEscapes(rel string) bool {
	return rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator))
}

// fileSHA256 returns the full-file SHA-256 hex digest, reusing the bounded
// in-memory cache keyed by (abs path, size, mtime) for unchanged files.
func (c *resourceCache) fileSHA256(absPath string, root *os.Root, rootRel string, size, modNano int64) (string, bool) {
	key := resourceHashKey{absPath: absPath, size: size, modNano: modNano}
	c.hashMu.Lock()
	if sum, ok := c.hashes[key]; ok {
		c.hashMu.Unlock()
		return sum, true
	}
	c.hashMu.Unlock()
	f, err := root.Open(rootRel)
	if err != nil {
		return "", false
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != size || info.ModTime().UnixNano() != modNano {
		return "", false
	}
	hasher := sha256.New()
	n, err := io.Copy(hasher, io.LimitReader(f, maxResourceFileBytes+1))
	if err != nil || n != size {
		return "", false
	}
	sum := hex.EncodeToString(hasher.Sum(nil))
	c.hashMu.Lock()
	if len(c.hashes) >= maxResourceHashCache {
		c.hashes = make(map[resourceHashKey]string)
	}
	c.hashes[key] = sum
	c.hashMu.Unlock()
	return sum, true
}

// resourceFingerprint is a cheap change detector used to invalidate cached
// per-Worker indexes and resource counts without rescanning files.
func resourceFingerprint(rec model.WorkerRecord, dataDir, projectRoot string) string {
	h := fnv.New64a()
	fmt.Fprintf(h, "%s\x00%s\x00%d\x00", rec.ID, rec.ProjectID, len(rec.ChangedPaths))
	for _, p := range rec.ChangedPaths {
		h.Write([]byte(p))
		h.Write([]byte{0})
	}
	fmt.Fprintf(h, "\x00%s\x00", projectRoot)
	if projectRoot != "" {
		if info, err := os.Lstat(projectRoot); err == nil {
			fmt.Fprintf(h, "p:%d:%d;", info.ModTime().UnixNano(), info.Size())
		}
	}
	if root, ok := deliverableScanRoot(dataDir, rec.ID); ok {
		if info, err := os.Lstat(root); err == nil {
			fmt.Fprintf(h, "a:%d:%d;", info.ModTime().UnixNano(), info.Size())
		}
		if entries, err := os.ReadDir(root); err == nil && len(entries) <= 64 {
			for _, de := range entries {
				if info, err := de.Info(); err == nil {
					fmt.Fprintf(h, "%s:%v:%d:%d;", de.Name(), info.IsDir(), info.ModTime().UnixNano(), info.Size())
				}
			}
		}
	}
	return strconv.FormatUint(h.Sum64(), 16)
}
