package api

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func artifactsRootForTest(t *testing.T, env *apiEnv, workerID string) string {
	t.Helper()
	dir := filepath.Join(env.st.CanonicalDataDir(), "artifacts", workerID)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	return dir
}

func writeResourceFile(t *testing.T, root, rel string, data []byte) string {
	t.Helper()
	p := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, data, 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

type resourceListDecoded struct {
	Resources  []map[string]any `json:"resources"`
	NextCursor string           `json:"nextCursor"`
}

func decodeResourceList(t *testing.T, raw []byte) resourceListDecoded {
	t.Helper()
	var out resourceListDecoded
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode list %s: %v", raw, err)
	}
	return out
}

func responseErrorCode(t *testing.T, raw []byte) string {
	t.Helper()
	var out struct {
		Error struct {
			Code string `json:"code"`
		} `json:"error"`
	}
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode error %s: %v", raw, err)
	}
	return out.Error.Code
}

func TestResourcesAuthAndMethodChecks(t *testing.T) {
	env := newAPIEnv(t)
	for _, path := range []string{"/v1/resources/list", "/v1/resources/content"} {
		if status, raw := env.do(http.MethodPost, path, map[string]any{"id": "x"}, ""); status != 401 {
			t.Fatalf("unauthenticated %s status=%d body=%s", path, status, raw)
		}
		if status, raw := env.do(http.MethodGet, path, nil, env.token); status != 405 {
			t.Fatalf("GET %s status=%d body=%s", path, status, raw)
		}
	}
}

func TestResourcesDeliverablesListAndSubresourceContent(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-art", "idle", "done", ""))
	art := artifactsRootForTest(t, env, "w-art")
	pngData := []byte("\x89PNG\r\n\x1a\nfake-png")
	html := []byte("<!doctype html><link rel=stylesheet href=\"assets/style.css\"><script src=\"assets/app.js\"></script>")
	js := []byte("console.log('deliverable-js');\n")
	css := []byte("body{color:#123456}\n")
	writeResourceFile(t, art, "report.png", pngData)
	writeResourceFile(t, art, "site/index.html", html)
	writeResourceFile(t, art, "site/assets/app.js", js)
	writeResourceFile(t, art, "site/assets/style.css", css)
	writeResourceFile(t, art, "site/pixel.png", pngData)

	status, raw := env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-art"}, env.token)
	if status != 200 {
		t.Fatalf("list status=%d body=%s", status, raw)
	}
	out := decodeResourceList(t, raw)
	byRel := make(map[string]map[string]any, len(out.Resources))
	for _, item := range out.Resources {
		rel, _ := item["relPath"].(string)
		byRel[rel] = item
	}
	if len(out.Resources) != 3 {
		t.Fatalf("resources=%v", out.Resources)
	}
	for _, excluded := range []string{"site/assets/app.js", "site/assets/style.css"} {
		if _, ok := byRel[excluded]; ok {
			t.Fatalf("web dependency %q must not be listed: %v", excluded, out.Resources)
		}
	}
	htmlItem, ok := byRel["site/index.html"]
	if !ok {
		t.Fatalf("missing index.html: %v", out.Resources)
	}
	exactKeys := []string{
		"id", "workerId", "workerTitle", "projectId", "projectName", "nodeId",
		"name", "relPath", "kind", "mime", "sizeBytes", "sha256", "modifiedAt", "origin",
	}
	if len(htmlItem) != len(exactKeys) {
		t.Fatalf("resource item keys = %v", htmlItem)
	}
	for _, key := range exactKeys {
		if _, ok := htmlItem[key]; !ok {
			t.Fatalf("resource item missing %q: %v", key, htmlItem)
		}
	}
	if htmlItem["kind"] != "web" || htmlItem["origin"] != "deliverable" || htmlItem["mime"] != "text/html; charset=utf-8" ||
		htmlItem["name"] != "index.html" || htmlItem["workerId"] != "w-art" || htmlItem["workerTitle"] != "Result task" ||
		htmlItem["projectId"] != "demo" || htmlItem["projectName"] != "project" || htmlItem["nodeId"] != env.cfg.NodeID ||
		htmlItem["sizeBytes"].(float64) != float64(len(html)) || htmlItem["sha256"] != sha256Hex(html) {
		t.Fatalf("index.html item = %v", htmlItem)
	}
	if _, err := time.Parse(time.RFC3339Nano, htmlItem["modifiedAt"].(string)); err != nil {
		t.Fatalf("modifiedAt=%v err=%v", htmlItem["modifiedAt"], err)
	}
	pngItem := byRel["report.png"]
	if pngItem["kind"] != "image" || pngItem["mime"] != "image/png" || pngItem["origin"] != "deliverable" || pngItem["sha256"] != sha256Hex(pngData) {
		t.Fatalf("report.png item = %v", pngItem)
	}
	if _, ok := byRel["site/pixel.png"]; !ok {
		t.Fatalf("nested image missing: %v", out.Resources)
	}

	htmlID := htmlItem["id"].(string)
	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{
		"id": htmlID, "path": "assets/app.js",
	}, env.token)
	if status != 200 {
		t.Fatalf("subresource status=%d body=%s", status, raw)
	}
	sub := decodeBody[map[string]any](t, raw)
	if len(sub) != 9 {
		t.Fatalf("content response keys = %v", sub)
	}
	decodedJS, err := base64.StdEncoding.DecodeString(sub["dataBase64"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if string(decodedJS) != string(js) || sub["name"] != "app.js" || sub["totalSize"].(float64) != float64(len(js)) ||
		sub["offset"].(float64) != 0 || sub["nextOffset"].(float64) != float64(len(js)) || sub["eof"] != true ||
		sub["sha256"] != sha256Hex(js) || sub["id"] != htmlID {
		t.Fatalf("subresource response = %v", sub)
	}
	if mime, _ := sub["mime"].(string); len(mime) == 0 || !containsFold(mime, "javascript") {
		t.Fatalf("subresource mime = %q", mime)
	}

	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": htmlID}, env.token)
	if status != 200 {
		t.Fatalf("main content status=%d body=%s", status, raw)
	}
	main := decodeBody[map[string]any](t, raw)
	decodedHTML, err := base64.StdEncoding.DecodeString(main["dataBase64"].(string))
	if err != nil {
		t.Fatal(err)
	}
	if string(decodedHTML) != string(html) || main["mime"] != "text/html; charset=utf-8" || main["sha256"] != sha256Hex(html) {
		t.Fatalf("main content = %v", main)
	}
}

func containsFold(s, sub string) bool {
	return strings.Contains(strings.ToLower(s), strings.ToLower(sub))
}

func TestResourcesWorkspaceChangedPaths(t *testing.T) {
	env := newAPIEnv(t)
	rec := terminalWorkerRecord("w-ws", "idle", "done", "")
	rec.ChangedPaths = []string{
		"out.png", "build/generated.png", "notes.txt", "src/main.go", "missing.png",
		"node_modules/pkg/out.png", "dist/out.png", ".git/hooks/out.png",
	}
	createTerminalWorker(t, env, rec)
	writeResourceFile(t, env.project, "out.png", []byte("png-out"))
	writeResourceFile(t, env.project, "notes.txt", []byte("hello notes"))
	writeResourceFile(t, env.project, "build/generated.png", []byte("build-png"))
	writeResourceFile(t, env.project, "node_modules/pkg/out.png", []byte("nm-png"))
	writeResourceFile(t, env.project, "dist/out.png", []byte("dist-png"))
	writeResourceFile(t, env.project, ".git/hooks/out.png", []byte("git-png"))

	status, raw := env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-ws"}, env.token)
	if status != 200 {
		t.Fatalf("list status=%d body=%s", status, raw)
	}
	out := decodeResourceList(t, raw)
	byRel := make(map[string]map[string]any, len(out.Resources))
	for _, item := range out.Resources {
		byRel[item["relPath"].(string)] = item
	}
	if len(out.Resources) != 2 {
		t.Fatalf("workspace resources = %v", out.Resources)
	}
	for _, absent := range []string{"build/generated.png", "src/main.go", "missing.png", "node_modules/pkg/out.png", "dist/out.png", ".git/hooks/out.png"} {
		if _, ok := byRel[absent]; ok {
			t.Fatalf("workspace resource %q must not be listed: %v", absent, out.Resources)
		}
	}
	outItem := byRel["out.png"]
	notesItem := byRel["notes.txt"]
	if outItem == nil || notesItem == nil || outItem["origin"] != "workspace" || outItem["kind"] != "image" ||
		outItem["mime"] != "image/png" || notesItem["origin"] != "workspace" || notesItem["kind"] != "text" ||
		notesItem["mime"] != "text/plain; charset=utf-8" || notesItem["name"] != "notes.txt" {
		t.Fatalf("workspace items = %v", out.Resources)
	}
	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": notesItem["id"]}, env.token)
	if status != 200 {
		t.Fatalf("workspace content status=%d body=%s", status, raw)
	}
	content := decodeBody[map[string]any](t, raw)
	got, _ := base64.StdEncoding.DecodeString(content["dataBase64"].(string))
	if string(got) != "hello notes" || content["totalSize"].(float64) != 11 {
		t.Fatalf("workspace content = %v", content)
	}
}

func TestResourcesPathSafetyAndOpaqueIDs(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-sec", "idle", "done", ""))
	art := artifactsRootForTest(t, env, "w-sec")
	html := []byte("<html>safe</html>")
	writeResourceFile(t, art, "site/index.html", html)
	configPath := filepath.Join(env.dataDir, "config.json")
	if err := os.Symlink(configPath, filepath.Join(art, "leak.png")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink("/etc/passwd", filepath.Join(art, "site", "passwd.txt")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(env.dataDir, filepath.Join(art, "evil")); err != nil {
		t.Fatal(err)
	}

	status, raw := env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-sec"}, env.token)
	if status != 200 {
		t.Fatalf("list status=%d body=%s", status, raw)
	}
	out := decodeResourceList(t, raw)
	if len(out.Resources) != 1 || out.Resources[0]["relPath"] != "site/index.html" {
		t.Fatalf("symlinks must not be listed: %v", out.Resources)
	}
	htmlID := out.Resources[0]["id"].(string)

	for _, badPath := range []string{"/etc/passwd", "../../config.json", "../leak.png", "passwd.txt", "../../../config.json", "assets/../../../x.js", "\\secret.txt", ":secret.txt"} {
		status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": htmlID, "path": badPath}, env.token)
		if status != 403 && status != 400 {
			t.Fatalf("path %q status=%d body=%s", badPath, status, raw)
		}
		body := string(raw)
		for _, secret := range []string{env.dataDir, "fake-opencode-secret-key", "fake-kimi-secret-key", "/etc/passwd", "config.json"} {
			if containsFold(body, secret) {
				t.Fatalf("error response leaked %q: %s", secret, body)
			}
		}
	}

	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": "random-unknown-id"}, env.token)
	if status != 404 || responseErrorCode(t, raw) != "resource_not_found" {
		t.Fatalf("unknown id status=%d body=%s", status, raw)
	}
}

func TestResourcesPaginationFiltersAndLimits(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-page", "idle", "done", ""))
	art := artifactsRootForTest(t, env, "w-page")
	base := time.Now().Add(-time.Hour)
	for i := range 7 {
		p := writeResourceFile(t, art, fmt.Sprintf("p%02d.png", i), []byte(fmt.Sprintf("png-%d", i)))
		ts := base.Add(time.Duration(i) * time.Minute)
		if err := os.Chtimes(p, ts, ts); err != nil {
			t.Fatal(err)
		}
	}
	createTerminalWorker(t, env, terminalWorkerRecord("w-other", "idle", "done", ""))
	writeResourceFile(t, artifactsRootForTest(t, env, "w-other"), "other.png", []byte("other"))

	seen := map[string]bool{}
	var order []string
	cursor := ""
	for page := 0; page < 5; page++ {
		body := map[string]any{"workerId": "w-page", "limit": 3}
		if cursor != "" {
			body["cursor"] = cursor
		}
		status, raw := env.do(http.MethodPost, "/v1/resources/list", body, env.token)
		if status != 200 {
			t.Fatalf("page %d status=%d body=%s", page, status, raw)
		}
		out := decodeResourceList(t, raw)
		for _, item := range out.Resources {
			id := item["id"].(string)
			if seen[id] {
				t.Fatalf("duplicate resource across pages: %s", id)
			}
			seen[id] = true
			order = append(order, item["relPath"].(string))
		}
		if out.NextCursor == "" {
			break
		}
		if page == 4 {
			t.Fatalf("pagination did not terminate: %v", order)
		}
		cursor = out.NextCursor
	}
	wantOrder := []string{"p06.png", "p05.png", "p04.png", "p03.png", "p02.png", "p01.png", "p00.png"}
	if len(order) != len(wantOrder) {
		t.Fatalf("order = %v, want %v", order, wantOrder)
	}
	for i := range wantOrder {
		if order[i] != wantOrder[i] {
			t.Fatalf("order = %v, want %v", order, wantOrder)
		}
	}

	status, raw := env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-other"}, env.token)
	if status != 200 {
		t.Fatalf("filter status=%d body=%s", status, raw)
	}
	out := decodeResourceList(t, raw)
	if len(out.Resources) != 1 || out.Resources[0]["workerId"] != "w-other" || out.Resources[0]["relPath"] != "other.png" {
		t.Fatalf("worker filter = %v", out.Resources)
	}
	status, raw = env.do(http.MethodPost, "/v1/resources/list", map[string]any{"projectId": "demo", "limit": 200}, env.token)
	if status != 200 {
		t.Fatalf("project filter status=%d body=%s", status, raw)
	}
	if got := decodeResourceList(t, raw); len(got.Resources) != 8 {
		t.Fatalf("project filter resources = %d", len(got.Resources))
	}
	status, raw = env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-page", "projectId": "other-project"}, env.token)
	if status != 200 || decodeResourceList(t, raw).Resources == nil || len(decodeResourceList(t, raw).Resources) != 0 {
		t.Fatalf("mismatched project status=%d body=%s", status, raw)
	}
	if body := string(raw); !containsFold(body, `"resources":[]`) {
		t.Fatalf("empty resources must encode as []: %s", raw)
	}
	status, raw = env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "missing-worker"}, env.token)
	if status != 404 || responseErrorCode(t, raw) != "worker_not_found" {
		t.Fatalf("unknown worker status=%d body=%s", status, raw)
	}
	for _, limit := range []int{-1, 201} {
		status, raw = env.do(http.MethodPost, "/v1/resources/list", map[string]any{"limit": limit}, env.token)
		if status != 400 || responseErrorCode(t, raw) != "invalid_request" {
			t.Fatalf("limit %d status=%d body=%s", limit, status, raw)
		}
	}
	status, raw = env.do(http.MethodPost, "/v1/resources/list", map[string]any{"cursor": "bad-cursor"}, env.token)
	if status != 400 || responseErrorCode(t, raw) != "invalid_request" {
		t.Fatalf("bad cursor status=%d body=%s", status, raw)
	}
}

func TestWorkerSummaryResourceCountCachedUpdate(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-count", "idle", "done", ""))

	readCount := func() float64 {
		t.Helper()
		status, raw := env.do(http.MethodGet, "/v1/workers/w-count", nil, env.token)
		if status != 200 {
			t.Fatalf("get worker status=%d body=%s", status, raw)
		}
		summary := decodeBody[map[string]any](t, raw)
		counts := summary["counts"].(map[string]any)
		return counts["resourceCount"].(float64)
	}
	if got := readCount(); got != 0 {
		t.Fatalf("initial resourceCount = %v, want 0", got)
	}
	art := artifactsRootForTest(t, env, "w-count")
	writeResourceFile(t, art, "one.png", []byte("one"))
	if got := readCount(); got != 1 {
		t.Fatalf("resourceCount after first file = %v, want 1", got)
	}
	writeResourceFile(t, art, "two.png", []byte("two"))
	if got := readCount(); got != 2 {
		t.Fatalf("resourceCount after second file = %v, want 2", got)
	}
	status, raw := env.do(http.MethodGet, "/v1/workers?limit=200", nil, env.token)
	if status != 200 {
		t.Fatalf("list workers status=%d body=%s", status, raw)
	}
	var list struct {
		Workers []map[string]any `json:"workers"`
	}
	if err := json.Unmarshal(raw, &list); err != nil {
		t.Fatal(err)
	}
	found := false
	for _, worker := range list.Workers {
		if worker["id"] != "w-count" {
			continue
		}
		found = true
		counts := worker["counts"].(map[string]any)
		if counts["resourceCount"].(float64) != 2 {
			t.Fatalf("list counts.resourceCount = %v, want 2", counts["resourceCount"])
		}
	}
	if !found {
		t.Fatalf("w-count missing from list: %s", raw)
	}
}
