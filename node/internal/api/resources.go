package api

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
	"collab/node/internal/store"
)

const (
	resourceIndexTTL         = 5 * time.Second
	resourceCountTTL         = 10 * time.Second
	maxResourceHashCache     = 4096
	defaultResourceListLimit = 50
	maxResourceListLimit     = 200
	defaultChunkLength       = 1 << 20
	maxChunkLength           = 2 << 20
)

type resourceItem struct {
	ID          string `json:"id"`
	WorkerID    string `json:"workerId"`
	WorkerTitle string `json:"workerTitle"`
	ProjectID   string `json:"projectId"`
	ProjectName string `json:"projectName"`
	NodeID      string `json:"nodeId"`
	Name        string `json:"name"`
	RelPath     string `json:"relPath"`
	Kind        string `json:"kind"`
	Mime        string `json:"mime"`
	SizeBytes   int64  `json:"sizeBytes"`
	SHA256      string `json:"sha256"`
	ModifiedAt  string `json:"modifiedAt"`
	Origin      string `json:"origin"`
}

type resourcesListRequest struct {
	ProjectID string `json:"projectId"`
	WorkerID  string `json:"workerId"`
	Cursor    string `json:"cursor"`
	Limit     int    `json:"limit"`
}

type resourcesListResponse struct {
	Resources  []resourceItem `json:"resources"`
	NextCursor string         `json:"nextCursor"`
}

type resourcesContentRequest struct {
	ID     string `json:"id"`
	Path   string `json:"path"`
	Offset int64  `json:"offset"`
	Length int64  `json:"length"`
}

type resourcesContentResponse struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Mime       string `json:"mime"`
	Offset     int64  `json:"offset"`
	NextOffset int64  `json:"nextOffset"`
	EOF        bool   `json:"eof"`
	TotalSize  int64  `json:"totalSize"`
	SHA256     string `json:"sha256"`
	DataBase64 string `json:"dataBase64"`
}

type resourceHashKey struct {
	absPath string
	size    int64
	modNano int64
}

type workerResourceCache struct {
	fingerprint string
	items       []resourceEntry
	count       int
	builtAt     time.Time
	countAt     time.Time
}

// resourceCache holds short-TTL per-Worker resource indexes plus a bounded
// content-hash cache so repeated polls and chunk fetches avoid rescanning.
type resourceCache struct {
	mu      sync.Mutex
	workers map[string]*workerResourceCache
	hashMu  sync.Mutex
	hashes  map[resourceHashKey]string
}

func newResourceCache() *resourceCache {
	return &resourceCache{
		workers: make(map[string]*workerResourceCache),
		hashes:  make(map[resourceHashKey]string),
	}
}

func (c *resourceCache) cachedItems(workerID, fp string) ([]resourceEntry, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	w := c.workers[workerID]
	if w == nil || w.fingerprint != fp || time.Since(w.builtAt) >= resourceIndexTTL {
		return nil, false
	}
	return w.items, true
}

func (c *resourceCache) storeItems(workerID, fp string, items []resourceEntry) {
	now := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	c.workers[workerID] = &workerResourceCache{
		fingerprint: fp, items: items, count: len(items), builtAt: now, countAt: now,
	}
}

func (c *resourceCache) cachedCount(workerID, fp string) (int, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	w := c.workers[workerID]
	if w == nil || w.fingerprint != fp || time.Since(w.countAt) >= resourceCountTTL {
		return 0, false
	}
	return w.count, true
}

func (c *resourceCache) storeCount(workerID, fp string, count int) {
	now := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	w := c.workers[workerID]
	if w == nil || w.fingerprint != fp {
		w = &workerResourceCache{fingerprint: fp}
		c.workers[workerID] = w
	}
	w.count = count
	w.countAt = now
}

func formatModTime(modNano int64) string {
	return time.Unix(0, modNano).UTC().Format(time.RFC3339Nano)
}

func (s *Node) projectCatalog() map[string]config.ProjectConfig {
	projects := s.st.Projects()
	out := make(map[string]config.ProjectConfig, len(projects))
	for _, p := range projects {
		out[p.ID] = p
	}
	return out
}

func (s *Node) workerResourceIndex(rec model.WorkerRecord, projects map[string]config.ProjectConfig) []resourceEntry {
	project, hasProject := projects[rec.ProjectID]
	projectRoot := ""
	if hasProject {
		projectRoot = project.Root
	}
	dataDir := s.st.CanonicalDataDir()
	fp := resourceFingerprint(rec, dataDir, projectRoot)
	if items, ok := s.resources.cachedItems(rec.ID, fp); ok {
		return items
	}
	projectName := rec.ProjectName
	if projectName == "" && hasProject {
		projectName = project.Name()
	}
	items := scanWorkerResources(s.resources, dataDir, s.st.NodeID(), rec, projectName, projectRoot)
	s.resources.storeItems(rec.ID, fp, items)
	return items
}

func (s *Node) workerResourceCount(rec model.WorkerRecord, projects map[string]config.ProjectConfig) int {
	project, hasProject := projects[rec.ProjectID]
	projectRoot := ""
	if hasProject {
		projectRoot = project.Root
	}
	fp := resourceFingerprint(rec, s.st.CanonicalDataDir(), projectRoot)
	if count, ok := s.resources.cachedCount(rec.ID, fp); ok {
		return count
	}
	count := len(s.workerResourceIndex(rec, projects))
	s.resources.storeCount(rec.ID, fp, count)
	return count
}

// fillResourceCounts sets counts.resourceCount on each summary from the cached
// per-Worker resource index.
func (s *Node) fillResourceCounts(summaries []model.WorkerSummary) {
	if len(summaries) == 0 {
		return
	}
	recs, err := s.st.ListWorkers()
	if err != nil {
		return
	}
	byID := make(map[string]model.WorkerRecord, len(recs))
	for _, rec := range recs {
		byID[rec.ID] = rec
	}
	projects := s.projectCatalog()
	for i := range summaries {
		if rec, ok := byID[summaries[i].ID]; ok {
			summaries[i].Counts.ResourceCount = s.workerResourceCount(rec, projects)
		}
	}
}

func (s *Node) fillResourceCount(summary *model.WorkerSummary) {
	if summary == nil {
		return
	}
	rec, err := s.st.GetWorker(summary.ID)
	if err != nil {
		return
	}
	summary.Counts.ResourceCount = s.workerResourceCount(rec, s.projectCatalog())
}

func (s *Node) handleResourcesList(w http.ResponseWriter, r *http.Request) {
	var req resourcesListRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	req.WorkerID = strings.TrimSpace(req.WorkerID)
	req.Cursor = strings.TrimSpace(req.Cursor)
	if req.Limit == 0 {
		req.Limit = defaultResourceListLimit
	}
	if req.Limit < 1 || req.Limit > maxResourceListLimit {
		writeError(w, 400, "invalid_request", "limit must be 1-200")
		return
	}
	var recs []model.WorkerRecord
	if req.WorkerID != "" {
		rec, err := s.st.GetWorker(req.WorkerID)
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, 404, "worker_not_found", "worker not found")
			return
		}
		if err != nil {
			writeError(w, 500, "internal_error", "failed to load worker")
			return
		}
		if req.ProjectID != "" && rec.ProjectID != req.ProjectID {
			writeJSON(w, 200, resourcesListResponse{Resources: []resourceItem{}, NextCursor: ""})
			return
		}
		recs = append(recs, rec)
	} else {
		all, err := s.st.ListWorkers()
		if err != nil {
			writeError(w, 500, "internal_error", "failed to list workers")
			return
		}
		for _, rec := range all {
			if req.ProjectID != "" && rec.ProjectID != req.ProjectID {
				continue
			}
			recs = append(recs, rec)
		}
	}
	projects := s.projectCatalog()
	allEntries := make([]resourceEntry, 0)
	for _, rec := range recs {
		allEntries = append(allEntries, s.workerResourceIndex(rec, projects)...)
	}
	sortResourceEntries(allEntries)
	start := 0
	if req.Cursor != "" {
		found := false
		for i := range allEntries {
			if allEntries[i].ID == req.Cursor {
				start = i + 1
				found = true
				break
			}
		}
		if !found {
			writeError(w, 400, "invalid_request", "invalid cursor")
			return
		}
	}
	page := make([]resourceItem, 0, req.Limit)
	next := ""
	if start < len(allEntries) {
		end := start + req.Limit
		if end > len(allEntries) {
			end = len(allEntries)
		}
		for _, entry := range allEntries[start:end] {
			page = append(page, entry.resourceItem)
		}
		if end < len(allEntries) {
			next = page[len(page)-1].ID
		}
	}
	writeJSON(w, 200, resourcesListResponse{Resources: page, NextCursor: next})
}

func (s *Node) findResourceEntry(id string) (resourceEntry, bool) {
	recs, err := s.st.ListWorkers()
	if err != nil {
		return resourceEntry{}, false
	}
	projects := s.projectCatalog()
	for _, rec := range recs {
		for _, entry := range s.workerResourceIndex(rec, projects) {
			if entry.ID == id {
				return entry, true
			}
		}
	}
	return resourceEntry{}, false
}

func (s *Node) resolveResourceBase(entry resourceEntry) (string, bool) {
	dataDir := s.st.CanonicalDataDir()
	switch entry.Origin {
	case "deliverable":
		return deliverableScanRoot(dataDir, entry.WorkerID)
	case "workspace":
		project, err := s.st.GetProject(entry.ProjectID)
		if err != nil {
			return "", false
		}
		root := filepath.Clean(project.Root)
		if config.PathsOverlap(root, dataDir) {
			return "", false
		}
		resolved, err := filepath.EvalSymlinks(root)
		if err != nil {
			return "", false
		}
		resolved = filepath.Clean(resolved)
		if config.PathsOverlap(resolved, dataDir) {
			return "", false
		}
		if info, err := os.Stat(resolved); err != nil || !info.IsDir() {
			return "", false
		}
		return resolved, true
	default:
		return "", false
	}
}

func (s *Node) handleResourcesContent(w http.ResponseWriter, r *http.Request) {
	var req resourcesContentRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.ID = strings.TrimSpace(req.ID)
	if req.ID == "" {
		writeError(w, 400, "invalid_request", "id is required")
		return
	}
	if req.Offset < 0 {
		writeError(w, 400, "invalid_request", "offset must be non-negative")
		return
	}
	length := req.Length
	if length <= 0 {
		length = defaultChunkLength
	}
	if length > maxChunkLength {
		length = maxChunkLength
	}
	entry, ok := s.findResourceEntry(req.ID)
	if !ok {
		writeError(w, 404, "resource_not_found", "resource not found")
		return
	}
	baseRoot, ok := s.resolveResourceBase(entry)
	if !ok {
		writeError(w, 404, "resource_not_found", "resource not found")
		return
	}
	target, rerr := resolveResourceTarget(baseRoot, s.st.CanonicalDataDir(), entry.Origin == "workspace", entry.RelPath, req.Path)
	if rerr != nil {
		writeError(w, rerr.Status, rerr.Code, rerr.Message)
		return
	}
	root, err := os.OpenRoot(target.baseRoot)
	if err != nil {
		writeError(w, 404, "resource_not_found", "resource not found")
		return
	}
	defer root.Close()
	f, err := root.Open(target.rel)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			writeError(w, 404, "resource_not_found", "resource not found")
		} else {
			writeError(w, 403, "path_outside_root", "resource cannot be opened")
		}
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		writeError(w, 400, "invalid_request", "resource is not a regular file")
		return
	}
	size := info.Size()
	if size < 0 || size > maxResourceFileBytes {
		writeError(w, 400, "invalid_request", "resource exceeds the 32 MiB limit")
		return
	}
	modNano := info.ModTime().UnixNano()
	if req.Path == "" {
		if entry.SizeBytes != size || entry.modNano != modNano {
			writeError(w, 409, "resource_changed", "resource changed; refresh the list and retry")
			return
		}
	} else if target.size != size || target.modNano != modNano {
		writeError(w, 409, "resource_changed", "resource changed; refresh the list and retry")
		return
	}
	if req.Offset > size {
		writeError(w, 400, "invalid_request", "offset is out of range")
		return
	}
	readLen := length
	if remaining := size - req.Offset; readLen > remaining {
		readLen = remaining
	}
	var data []byte
	if readLen > 0 {
		data = make([]byte, readLen)
		if _, err := io.ReadFull(io.NewSectionReader(f, req.Offset, readLen), data); err != nil {
			writeError(w, 500, "internal_error", "failed to read resource")
			return
		}
	}
	hasher := sha256.New()
	if _, err := io.Copy(hasher, io.NewSectionReader(f, 0, size)); err != nil {
		writeError(w, 500, "internal_error", "failed to read resource")
		return
	}
	after, err := f.Stat()
	if err != nil || after.Size() != size || after.ModTime().UnixNano() != modNano {
		writeError(w, 409, "resource_changed", "resource changed; refresh the list and retry")
		return
	}
	nextOffset := req.Offset + int64(len(data))
	writeJSON(w, 200, resourcesContentResponse{
		ID: req.ID, Name: target.name, Mime: target.mime,
		Offset: req.Offset, NextOffset: nextOffset, EOF: nextOffset >= size,
		TotalSize: size, SHA256: hex.EncodeToString(hasher.Sum(nil)),
		DataBase64: base64.StdEncoding.EncodeToString(data),
	})
}
