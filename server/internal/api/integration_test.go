package api

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"collab/server/internal/tlsutil"
)

func TestAdminAuthPairingTLSPinAndDeviceBasics(t *testing.T) {
	env := newTestEnv(t)

	status, raw := env.do("GET", "/healthz", nil)
	if status != 200 || !strings.Contains(string(raw), `"status":"ok"`) {
		t.Fatalf("healthz = %d %s", status, raw)
	}
	// Admin APIs require the custom header and authentication.
	if status, _ := env.do("GET", "/admin/api/overview", nil); status != 403 {
		t.Fatalf("admin without header status = %d", status)
	}
	if status, _ := env.do("GET", "/admin/api/overview", nil, withAdminHeader()); status != 401 {
		t.Fatalf("admin without auth status = %d", status)
	}
	if status, _ := env.do("POST", "/admin/api/session", map[string]string{"token": "wrong-token-000000"}, withAdminHeader()); status != 401 {
		t.Fatalf("wrong admin token status = %d", status)
	}
	// Loopback/token separation: device token must not authenticate admin.
	cookie := env.adminLogin()
	status, raw = env.do("GET", "/admin/api/overview", nil, withAdminHeader(), func(r *http.Request) { r.AddCookie(cookie) })
	if status != 200 || !strings.Contains(string(raw), `"serverName":"test server"`) {
		t.Fatalf("overview = %d %s", status, raw)
	}

	// Admin pairing generates the exact QR payload containing only public data.
	status, raw = env.adminReq("POST", "/admin/api/pairing", nil)
	if status != 201 {
		t.Fatalf("pairing create = %d %s", status, raw)
	}
	view := decodeJSON[pairingViewResp](t, raw)
	if view.Payload.V != 1 || view.Payload.Origin != "https://127.0.0.1:7443" ||
		view.Payload.Code != view.Code || view.Payload.SPKI != env.tlsRes.Info.SPKI || view.Payload.Name != "test server" {
		t.Fatalf("pairing payload = %+v", view)
	}
	if !strings.HasPrefix(view.QRPNGDataURL, "data:image/png;base64,") || !strings.Contains(view.QRPayload, `"spki":"`+env.tlsRes.Info.SPKI+`"`) {
		t.Fatalf("pairing QR fields missing: %s", view.QRPayload)
	}
	if strings.Contains(view.QRPayload, "token") || strings.Contains(view.QRPayload, "api") {
		t.Fatalf("QR payload contains unexpected fields: %s", view.QRPayload)
	}
	// Pairing code is one-time; wrong/used codes fail.
	if status, _ := env.do("POST", "/v1/pair", map[string]string{"code": "bogus", "deviceName": "phone"}); status != 401 {
		t.Fatalf("bogus pair status = %d", status)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": view.Code, "deviceName": "phone"})
	if status != 200 {
		t.Fatalf("pair = %d %s", status, raw)
	}
	var paired struct {
		DeviceID    string `json:"deviceId"`
		DeviceToken string `json:"deviceToken"`
		ServerName  string `json:"serverName"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil {
		t.Fatal(err)
	}
	if paired.DeviceID == "" || paired.DeviceToken == "" || paired.ServerName != "test server" {
		t.Fatalf("pair response = %s", raw)
	}
	if status, _ := env.do("POST", "/v1/pair", map[string]string{"code": view.Code, "deviceName": "phone2"}); status != 401 {
		t.Fatalf("reused pairing code status = %d", status)
	}
	// Device auth is required on /v1 endpoints.
	if status, raw := env.do("GET", "/v1/projects", nil); status != 401 || !strings.Contains(string(raw), `"code":"unauthorized"`) {
		t.Fatalf("unauth projects = %d %s", status, raw)
	}
	// A device token cannot access admin APIs.
	if status, _ := env.do("GET", "/admin/api/overview", nil, withAdminHeader(), withBearer(paired.DeviceToken)); status != 401 {
		t.Fatalf("device token admin access = %d", status)
	}

	// TLS SPKI pin + hostname validation as the Android app performs it.
	var pinnedErr error
	pinnedClient := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{
		InsecureSkipVerify: true,
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				pinnedErr = errors.New("no certificate")
				return pinnedErr
			}
			leaf, err := x509.ParseCertificate(rawCerts[0])
			if err != nil {
				pinnedErr = err
				return err
			}
			if err := leaf.VerifyHostname("127.0.0.1"); err != nil {
				pinnedErr = err
				return err
			}
			pin, err := tlsutil.SPKIPin(leaf)
			if err != nil {
				pinnedErr = err
				return err
			}
			if pin != view.Payload.SPKI {
				pinnedErr = errors.New("SPKI mismatch")
				return pinnedErr
			}
			return nil
		},
	}}}
	resp, err := pinnedClient.Get(env.ts.URL + "/healthz")
	if err != nil {
		t.Fatalf("pinned TLS request failed: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 || pinnedErr != nil {
		t.Fatalf("pinned TLS check status=%d err=%v", resp.StatusCode, pinnedErr)
	}

	// Device projects omit host roots; catalog omits maxToolPolicy.
	status, raw = env.do("GET", "/v1/projects", nil, withBearer(paired.DeviceToken))
	if status != 200 {
		t.Fatalf("projects = %d %s", status, raw)
	}
	if !strings.Contains(string(raw), `"allowWrite":true`) || strings.Contains(string(raw), env.project) || strings.Contains(string(raw), `"root"`) {
		t.Fatalf("projects leaked or wrong: %s", raw)
	}
	status, raw = env.do("GET", "/v1/catalog", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"alias":"m1"`) || strings.Contains(string(raw), "maxToolPolicy") {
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
		"modelAlias": "m1", "effort": "low", "toolPolicy": "read_only", "defaultProjectId": "demo",
	}, withBearer(paired.DeviceToken))
	if status != 201 {
		t.Fatalf("create profile = %d %s", status, raw)
	}
	profile := decodeJSON[map[string]any](t, raw)
	if profile["revision"].(float64) != 1 || profile["archived"].(bool) || profile["id"] == "" {
		t.Fatalf("profile = %s", raw)
	}
	profileID := profile["id"].(string)
	status, raw = env.do("GET", "/v1/profiles", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), profileID) {
		t.Fatalf("list profiles = %d %s", status, raw)
	}
	updateBody := map[string]any{
		"name": "Reviewer 2", "slug": "reviewer", "intendedUse": "reviews", "prompt": "Be careful.",
		"modelAlias": "m1", "effort": "low", "toolPolicy": "read_only", "defaultProjectId": "demo", "revision": 1,
	}
	status, raw = env.do("PUT", "/v1/profiles/"+profileID, updateBody, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"revision":2`) {
		t.Fatalf("profile update = %d %s", status, raw)
	}
	status, raw = env.do("PUT", "/v1/profiles/"+profileID, updateBody, withBearer(paired.DeviceToken))
	if status != 409 || !strings.Contains(string(raw), `"code":"revision_conflict"`) {
		t.Fatalf("stale profile update = %d %s", status, raw)
	}
	bad := map[string]any{"name": "Bad", "modelAlias": "m1", "effort": "max", "toolPolicy": "read_only", "revision": 2}
	if status, raw := env.do("PUT", "/v1/profiles/"+profileID, bad, withBearer(paired.DeviceToken)); status != 400 || !strings.Contains(string(raw), `"code":"invalid_effort"`) {
		t.Fatalf("invalid effort update = %d %s", status, raw)
	}
	bad = map[string]any{"name": "Too broad", "modelAlias": "ro", "toolPolicy": "read_write", "revision": 2}
	if status, raw := env.do("PUT", "/v1/profiles/"+profileID, bad, withBearer(paired.DeviceToken)); status != 400 || !strings.Contains(string(raw), `"code":"tool_policy_not_allowed"`) {
		t.Fatalf("policy update on same profile = %d %s", status, raw)
	}
	// A separate read_write profile for project allowWrite enforcement.
	rw := env.createProfile(paired.DeviceToken, map[string]any{
		"name": "Writer", "slug": "writer", "modelAlias": "m1", "toolPolicy": "read_write",
	})
	rwID := rw["id"].(string)
	status, raw = env.do("POST", "/v1/workers", map[string]any{
		"requestId": "rw-readonly-project", "projectId": "readonly", "profileId": rwID, "brief": "write",
	}, withBearer(paired.DeviceToken))
	if status != 403 || !strings.Contains(string(raw), `"code":"write_not_allowed"`) {
		t.Fatalf("read_write on readonly project = %d %s", status, raw)
	}

	status, raw = env.do("DELETE", "/v1/profiles/"+profileID+"?revision=2", nil, withBearer(paired.DeviceToken))
	if status != 200 || !strings.Contains(string(raw), `"archived":true`) || !strings.Contains(string(raw), `"revision":3`) {
		t.Fatalf("archive profile = %d %s", status, raw)
	}

	// Devices list, disconnect, revoke, and token invalidation.
	status, raw = env.adminReq("GET", "/admin/api/devices", nil)
	if status != 200 || !strings.Contains(string(raw), paired.DeviceID) || strings.Contains(string(raw), paired.DeviceToken) {
		t.Fatalf("admin devices = %d %s", status, raw)
	}
	status, raw = env.adminReq("POST", "/admin/api/devices/"+paired.DeviceID+"/disconnect", nil)
	if status != 200 || !strings.Contains(string(raw), `"connected":false`) {
		t.Fatalf("disconnect = %d %s", status, raw)
	}
	status, raw = env.adminReq("POST", "/admin/api/devices/"+paired.DeviceID+"/revoke", nil)
	if status != 200 || !strings.Contains(string(raw), `"revokedAt":"`) {
		t.Fatalf("revoke = %d %s", status, raw)
	}
	if status, _ := env.do("GET", "/v1/projects", nil, withBearer(paired.DeviceToken)); status != 401 {
		t.Fatalf("revoked token status = %d", status)
	}

	// Admin logs must not expose admin or device tokens.
	status, raw = env.adminReq("GET", "/admin/api/logs?limit=100", nil)
	if status != 200 {
		t.Fatalf("logs = %d %s", status, raw)
	}
	if strings.Contains(string(raw), paired.DeviceToken) || strings.Contains(string(raw), env.adminToken) {
		t.Fatalf("secret leaked into admin logs: %s", raw)
	}
	if !strings.Contains(string(raw), "device") {
		t.Fatalf("expected pairing log entries: %s", raw)
	}
	// Settings redacts admin token.
	status, raw = env.adminReq("GET", "/admin/api/settings", nil)
	if status != 200 || strings.Contains(string(raw), env.adminToken) || !strings.Contains(string(raw), `"tokenConfigured":true`) {
		t.Fatalf("settings = %d %s", status, raw)
	}
}
