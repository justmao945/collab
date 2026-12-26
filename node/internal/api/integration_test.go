package api

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestDeviceAuthTerminalPairingPlainHTTPAndDeviceBasics(t *testing.T) {
	env := newTestEnv(t)

	status, raw := env.do("GET", "/healthz", nil)
	if status != 200 || !strings.Contains(string(raw), `"status":"ok"`) {
		t.Fatalf("healthz = %d %s", status, raw)
	}
	// The web console and local config/admin routes no longer exist.
	for _, path := range []string{
		"/", "/index.html", "/assets/app.js",
		"/config/api/overview", "/config/api/settings", "/config/api/providers",
		"/admin/api/overview", "/admin/api/settings",
	} {
		if status, body := env.do("GET", path, nil); status != 404 {
			t.Fatalf("legacy GET %s = %d %s", path, status, body)
		}
	}
	if status, body := env.do("POST", "/config/api/pairing", nil); status != 404 {
		t.Fatalf("legacy config pairing = %d %s", status, body)
	}

	// Terminal pairing creates the exact QR payload containing only public data.
	pairing, err := env.node.CreatePairingCode()
	if err != nil {
		t.Fatalf("create pairing code: %v", err)
	}
	if pairing.Payload == "" || !strings.Contains(pairing.QR, "█") || !pairing.ExpiresAt.After(time.Now()) {
		t.Fatalf("terminal pairing = %+v", pairing)
	}
	if !strings.Contains(pairing.Payload, `"origin":"http://192.168.3.82:7443"`) ||
		!strings.Contains(pairing.Payload, `"code":"`+pairing.Code+`"`) {
		t.Fatalf("pairing QR payload missing fields: %s", pairing.Payload)
	}
	if strings.Contains(pairing.Payload, "spki") || strings.Contains(pairing.Payload, "https://") ||
		strings.Contains(pairing.Payload, "token") || strings.Contains(pairing.Payload, "api") {
		t.Fatalf("QR payload contains unexpected fields: %s", pairing.Payload)
	}
	// Pairing code is one-time; wrong/used codes fail.
	if status, _ := env.do("POST", "/v1/pair", map[string]string{"code": "bogus", "deviceName": "phone"}); status != 401 {
		t.Fatalf("bogus pair status = %d", status)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": pairing.Code, "deviceName": "phone"})
	if status != 200 {
		t.Fatalf("pair = %d %s", status, raw)
	}
	var paired struct {
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
		NodeName    string `json:"nodeName"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil {
		t.Fatal(err)
	}
	if paired.DeviceID == "" || paired.DeviceToken == "" || paired.NodeName != "test node" {
		t.Fatalf("pair response = %s", raw)
	}
	var pairFields map[string]any
	if err := json.Unmarshal(raw, &pairFields); err != nil || len(pairFields) != 3 {
		t.Fatalf("pair response fields = %v err=%v", pairFields, err)
	}
	if status, _ := env.do("POST", "/v1/pair", map[string]string{"code": pairing.Code, "deviceName": "phone2"}); status != 401 {
		t.Fatalf("reused pairing code status = %d", status)
	}
	// Any paired device is trusted for Node Config; keep a second device token
	// to inspect devices/logs after revoking the first device.
	operatorToken := env.pairDevice("operator")

	// Device auth is required on every /v1 endpoint except /v1/pair.
	if status, raw := env.do("GET", "/v1/projects", nil); status != 401 || !strings.Contains(string(raw), `"code":"unauthorized"`) {
		t.Fatalf("unauth projects = %d %s", status, raw)
	}
	for _, tc := range []struct{ method, path string }{
		{"GET", "/v1/node"},
		{"GET", "/v1/models"},
		{"GET", "/v1/profiles"},
		{"GET", "/v1/providers"},
		{"GET", "/v1/devices"},
		{"GET", "/v1/logs"},
		{"GET", "/v1/workers"},
		{"GET", "/v1/events"},
		{"GET", "/v1/catalog"},
		{"GET", "/v1/pairing"},
	} {
		if status, body := env.do(tc.method, tc.path, nil); status != 401 {
			t.Fatalf("unauth %s %s = %d %s", tc.method, tc.path, status, body)
		}
		if status, body := env.do(tc.method, tc.path, nil, withBearer(operatorToken)); tc.path == "/v1/catalog" || tc.path == "/v1/pairing" {
			if status != 404 {
				t.Fatalf("removed %s %s = %d %s", tc.method, tc.path, status, body)
			}
		}
	}
	if !strings.HasPrefix(env.ts.URL, "http://") {
		t.Fatalf("device test listener is not plaintext HTTP: %s", env.ts.URL)
	}
	resp, err := env.client.Get(env.ts.URL + "/healthz")
	if err != nil {
		t.Fatalf("plain HTTP health request failed: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Fatalf("plain HTTP health status=%d", resp.StatusCode)
	}

	// Device projects return full ProjectDetail including host roots; models
	// return NodeModel records with revisions; /v1/catalog is gone.
	status, raw = env.do("GET", "/v1/projects", nil, withBearer(paired.DeviceToken))
	if status != 200 {
		t.Fatalf("projects = %d %s", status, raw)
	}
	var projects struct {
		Projects []map[string]any `json:"projects"`
	}
	if err := json.Unmarshal(raw, &projects); err != nil {
		t.Fatalf("decode projects: %v", err)
	}
	var demo map[string]any
	for _, p := range projects.Projects {
		if p["id"] == "demo" {
			demo = p
		}
	}
	if demo == nil || demo["name"] != "Demo" || demo["root"] != env.project ||
		demo["maxWorkers"].(float64) != 2 || demo["revision"].(float64) != 1 {
		t.Fatalf("demo project = %v raw=%s", demo, raw)
	}
	if strings.Contains(string(raw), "allowWrite") {
		t.Fatalf("projects leaked policy fields: %s", raw)
	}
	status, raw = env.do("GET", "/v1/projects/demo", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"id":"demo"`) || !strings.Contains(string(raw), `"root":"`) {
		t.Fatalf("get project = %d %s", status, raw)
	}
	status, raw = env.do("GET", "/v1/models", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"alias":"m1"`) || !strings.Contains(string(raw), `"revision":1`) ||
		strings.Contains(string(raw), "maxToolPolicy") || strings.Contains(string(raw), "toolPolicy") {
		t.Fatalf("models = %d %s", status, raw)
	}
	status, raw = env.do("GET", "/v1/models/m1", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"alias":"m1"`) || !strings.Contains(string(raw), `"provider":"opencode-go"`) {
		t.Fatalf("get model = %d %s", status, raw)
	}
	if status, raw := env.do("GET", "/v1/catalog", nil, withBearer(paired.DeviceToken)); status != 404 || !strings.Contains(string(raw), `"code":"not_found"`) {
		t.Fatalf("catalog = %d %s", status, raw)
	}

	// Project reads enforce root containment, symlink escape, caps, and text.
	if err := os.WriteFile(filepath.Join(env.project, "note.txt"), []byte("line1\nline2\nline3\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	outside := filepath.Join(t.TempDir(), "secret.txt")
	if err := os.WriteFile(outside, []byte("top secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(env.project, "escape-link")); err != nil {
		t.Fatal(err)
	}
	read := func(path string, offset, limit int) (int, []byte) {
		return env.do("POST", "/v1/projects/read", map[string]any{
			"projectId": "demo", "path": path, "offset": offset, "limit": limit,
		}, withBearer(paired.DeviceToken))
	}
	status, raw = read("", 0, 0)
	if status != 200 || !strings.Contains(string(raw), `"kind":"directory"`) || !strings.Contains(string(raw), `"name":"src"`) || !strings.Contains(string(raw), `"directory":true`) {
		t.Fatalf("dir read = %d %s", status, raw)
	}
	status, raw = read("note.txt", 1, 2)
	if status != 200 || !strings.Contains(string(raw), `"kind":"file"`) || !strings.Contains(string(raw), `"content":"line2\nline3\n"`) || !strings.Contains(string(raw), `"truncated":false`) {
		t.Fatalf("file read = %d %s", status, raw)
	}
	status, raw = read("note.txt", 1, 1)
	if status != 200 || !strings.Contains(string(raw), `"truncated":true`) {
		t.Fatalf("file truncated read = %d %s", status, raw)
	}
	for _, bad := range []string{"../outside", "/etc/passwd", "escape-link"} {
		if status, raw := read(bad, 0, 0); status != 403 || !strings.Contains(string(raw), `"code":"path_outside_root"`) {
			t.Fatalf("unsafe read %q = %d %s", bad, status, raw)
		}
	}
	if status, raw := read("missing.txt", 0, 0); status != 404 || !strings.Contains(string(raw), `"code":"not_found"`) {
		t.Fatalf("missing read = %d %s", status, raw)
	}

	// Profiles: create, optimistic revisions, validation, archive.
	status, raw = env.do("POST", "/v1/profiles", map[string]any{
		"name": "Reviewer", "slug": "reviewer", "intendedUse": "reviews", "prompt": "Be careful.",
		"modelAlias": "m1", "effort": "low",
	}, withBearer(paired.DeviceToken))
	if status != 201 {
		t.Fatalf("create profile = %d %s", status, raw)
	}
	profile := decodeJSON[map[string]any](t, raw)
	if profile["revision"].(float64) != 1 || profile["archived"].(bool) || profile["id"] == "" {
		t.Fatalf("profile = %s", raw)
	}
	if _, exists := profile["toolPolicy"]; exists {
		t.Fatalf("profile still exposes toolPolicy: %s", raw)
	}
	if _, exists := profile["defaultProjectId"]; exists {
		t.Fatalf("profile still exposes defaultProjectId: %s", raw)
	}
	profileID := profile["id"].(string)
	status, raw = env.do("GET", "/v1/profiles", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), profileID) {
		t.Fatalf("list profiles = %d %s", status, raw)
	}
	updateBody := map[string]any{
		"name": "Reviewer 2", "slug": "reviewer", "intendedUse": "reviews", "prompt": "Be careful.",
		"modelAlias": "m1", "effort": "low", "revision": 1,
	}
	status, raw = env.do("PUT", "/v1/profiles/"+profileID, updateBody, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"revision":2`) {
		t.Fatalf("profile update = %d %s", status, raw)
	}
	status, raw = env.do("PUT", "/v1/profiles/"+profileID, updateBody, withBearer(paired.DeviceToken))
	if status != 409 || !strings.Contains(string(raw), `"code":"revision_conflict"`) {
		t.Fatalf("stale profile update = %d %s", status, raw)
	}
	bad := map[string]any{"name": "Bad", "modelAlias": "m1", "effort": "max", "revision": 2}
	if status, raw := env.do("PUT", "/v1/profiles/"+profileID, bad, withBearer(paired.DeviceToken)); status != 400 || !strings.Contains(string(raw), `"code":"invalid_effort"`) {
		t.Fatalf("invalid effort update = %d %s", status, raw)
	}

	status, raw = env.do("DELETE", "/v1/profiles/"+profileID+"?revision=2", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"archived":true`) || !strings.Contains(string(raw), `"revision":3`) {
		t.Fatalf("archive profile = %d %s", status, raw)
	}

	// Devices list, disconnect, revoke, and token invalidation via /v1.
	status, raw = env.do("GET", "/v1/devices", nil, withBearer(operatorToken))
	if status != 200 || !strings.Contains(string(raw), paired.DeviceID) ||
		strings.Contains(string(raw), paired.DeviceToken) || strings.Contains(string(raw), operatorToken) {
		t.Fatalf("devices = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/devices/"+paired.DeviceID+"/disconnect", nil, withBearer(operatorToken))
	if status != 200 || !strings.Contains(string(raw), `"connected":false`) {
		t.Fatalf("disconnect = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/devices/"+paired.DeviceID+"/revoke", nil, withBearer(operatorToken))
	if status != 200 || !strings.Contains(string(raw), `"revokedAt":"`) {
		t.Fatalf("revoke = %d %s", status, raw)
	}
	if status, _ := env.do("GET", "/v1/projects", nil, withBearer(paired.DeviceToken)); status != 401 {
		t.Fatalf("revoked token status = %d", status)
	}
	if status, raw := env.do("GET", "/v1/node", nil, withBearer(operatorToken)); status != 200 {
		t.Fatalf("operator token after revoke = %d %s", status, raw)
	}

	// Device logs must not expose device tokens or model credentials.
	status, raw = env.do("GET", "/v1/logs?limit=100", nil, withBearer(operatorToken))
	if status != 200 {
		t.Fatalf("logs = %d %s", status, raw)
	}
	if strings.Contains(string(raw), paired.DeviceToken) || strings.Contains(string(raw), operatorToken) {
		t.Fatalf("secret leaked into logs: %s", raw)
	}
	if !strings.Contains(string(raw), "device") {
		t.Fatalf("expected pairing log entries: %s", raw)
	}
	// Settings exposes SQLite-backed node configuration without tokens/secrets.
	status, raw = env.do("GET", "/v1/node", nil, withBearer(operatorToken))
	if status != 200 ||
		!strings.Contains(string(raw), `"nodeName":"test node"`) ||
		!strings.Contains(string(raw), `"publicOrigin":"http://192.168.3.82:7443"`) ||
		strings.Contains(string(raw), "tokenConfigured") ||
		strings.Contains(string(raw), "configToken") ||
		strings.Contains(string(raw), "configListen") {
		t.Fatalf("node settings = %d %s", status, raw)
	}
}
