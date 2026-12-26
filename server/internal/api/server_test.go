package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestAdminHandlerLoopbackOnlyAndRouteScopes(t *testing.T) {
	s := &Server{}

	// AdminHandler refuses non-loopback remotes even if invoked directly.
	rec := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/healthz", nil)
	req.RemoteAddr = "203.0.113.9:5555"
	s.AdminHandler().ServeHTTP(rec, req)
	if rec.Code != 403 {
		t.Fatalf("non-loopback admin request status=%d body=%s", rec.Code, rec.Body.String())
	}

	// Loopback admin health works without credentials.
	for _, addr := range []string{"127.0.0.1:5555", "[::1]:5555"} {
		rec = httptest.NewRecorder()
		req = httptest.NewRequest("GET", "/healthz", nil)
		req.RemoteAddr = addr
		s.AdminHandler().ServeHTTP(rec, req)
		if rec.Code != 200 {
			t.Fatalf("loopback admin health from %s status=%d body=%s", addr, rec.Code, rec.Body.String())
		}
	}

	// Admin API still requires the CSRF custom header, but no token/cookie.
	rec = httptest.NewRecorder()
	req = httptest.NewRequest("GET", "/admin/api/overview", nil)
	req.RemoteAddr = "127.0.0.1:5555"
	s.AdminHandler().ServeHTTP(rec, req)
	if rec.Code != 403 {
		t.Fatalf("admin API without X-Collab-Admin status=%d", rec.Code)
	}

	// The LAN listener never exposes admin routes or the admin SPA.
	for _, path := range []string{"/", "/index.html", "/assets/app.js", "/admin/api/overview", "/admin/api/settings"} {
		rec = httptest.NewRecorder()
		s.ServeHTTP(rec, httptest.NewRequest("GET", path, nil))
		if rec.Code != 404 {
			t.Fatalf("LAN GET %s status=%d body=%s", path, rec.Code, rec.Body.String())
		}
	}

	// The plaintext admin listener never exposes device/pairing APIs.
	for _, tc := range []struct{ method, path string }{
		{"GET", "/v1/projects"},
		{"GET", "/v1/catalog"},
		{"POST", "/v1/pair"},
		{"GET", "/v1/events"},
		{"GET", "/v1/ws"},
	} {
		rec = httptest.NewRecorder()
		req = httptest.NewRequest(tc.method, tc.path, nil)
		req.RemoteAddr = "127.0.0.1:5555"
		s.AdminHandler().ServeHTTP(rec, req)
		if rec.Code != 404 {
			t.Fatalf("admin HTTP %s %s status=%d body=%s", tc.method, tc.path, rec.Code, rec.Body.String())
		}
	}
}

func TestPairingCodeExpiryAndRevoke(t *testing.T) {
	pm := newPairingManager(time.Minute)
	now := time.Unix(1800000000, 0)
	pm.now = func() time.Time { return now }
	code, ok := pm.Create()
	if !ok || code.Code == "" {
		t.Fatal("create pairing code failed")
	}
	now = now.Add(2 * time.Minute)
	if pm.Consume(code.Code) {
		t.Fatal("expired pairing code accepted")
	}
	code2, ok := pm.Create()
	if !ok {
		t.Fatal("create second code failed")
	}
	if !pm.Revoke(code2.Code) || pm.Consume(code2.Code) {
		t.Fatal("revoked pairing code still usable")
	}
	pm.SetTTL(30 * time.Second)
	code3, ok := pm.Create()
	if !ok || !code3.ExpiresAt.Equal(now.Add(30*time.Second)) {
		t.Fatalf("ttl update not applied: %+v ok=%v", code3, ok)
	}
	_ = http.StatusOK
}
