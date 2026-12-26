package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"collab/server/internal/config"
)

func TestAdminLoopbackAndTokenAuthorization(t *testing.T) {
	loop := &Server{cfg: &config.Config{Admin: config.AdminConfig{Mode: config.AdminModeLoopback}}}
	req := httptest.NewRequest("GET", "/admin/api/overview", nil)
	req.RemoteAddr = "127.0.0.1:5555"
	if !loop.adminAuthorized(req) {
		t.Fatal("loopback remote should be authorized in loopback mode")
	}
	req.RemoteAddr = "[::1]:5555"
	if !loop.adminAuthorized(req) {
		t.Fatal("IPv6 loopback remote should be authorized in loopback mode")
	}
	req.RemoteAddr = "203.0.113.9:5555"
	if loop.adminAuthorized(req) {
		t.Fatal("non-loopback remote authorized in loopback mode")
	}

	token := "admin-token-0123456789abcdef"
	tok := &Server{cfg: &config.Config{Admin: config.AdminConfig{Mode: config.AdminModeToken, Token: token}}}
	req = httptest.NewRequest("GET", "/admin/api/overview", nil)
	req.RemoteAddr = "203.0.113.9:5555"
	if tok.adminAuthorized(req) {
		t.Fatal("unauthenticated token-mode request authorized")
	}
	req.Header.Set("Authorization", "Bearer "+token)
	if !tok.adminAuthorized(req) {
		t.Fatal("valid admin bearer token rejected")
	}
	req.Header.Del("Authorization")
	req.AddCookie(&http.Cookie{Name: "collab_admin", Value: tok.adminSessionCookieValue()})
	if !tok.adminAuthorized(req) {
		t.Fatal("valid admin session cookie rejected")
	}
	req.Header.Set("Cookie", "collab_admin=wrong")
	if tok.adminAuthorized(req) {
		t.Fatal("invalid admin cookie accepted")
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
}
