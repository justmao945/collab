package api

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func loopbackRequest(method, path string) *http.Request {
	req := httptest.NewRequest(method, path, nil)
	req.RemoteAddr = "127.0.0.1:5555"
	return req
}

func TestEmbeddedAdminAssetsServedOverLoopbackAdminHandler(t *testing.T) {
	s := &Server{}
	h := s.AdminHandler()
	index := httptest.NewRecorder()
	h.ServeHTTP(index, loopbackRequest("GET", "/"))
	if index.Code != 200 {
		t.Fatalf("GET / status=%d body=%s", index.Code, index.Body.String())
	}
	if got := index.Header().Get("X-Content-Type-Options"); got != "nosniff" {
		t.Fatalf("GET / X-Content-Type-Options=%q", got)
	}
	var jsPaths, cssPaths []string
	for _, part := range strings.Split(index.Body.String(), `"`) {
		if !strings.HasPrefix(part, "/assets/") {
			continue
		}
		switch {
		case strings.HasSuffix(part, ".js"):
			jsPaths = append(jsPaths, part)
		case strings.HasSuffix(part, ".css"):
			cssPaths = append(cssPaths, part)
		}
	}
	if len(jsPaths) == 0 || len(cssPaths) == 0 {
		t.Fatalf("embedded admin index missing JS/CSS assets: js=%v css=%v", jsPaths, cssPaths)
	}

	check := func(path string, accept func(string) bool) {
		t.Helper()
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, loopbackRequest("GET", path))
		if rec.Code != 200 {
			t.Fatalf("GET %s status=%d body=%s", path, rec.Code, rec.Body.String())
		}
		if got := rec.Header().Get("X-Content-Type-Options"); got != "nosniff" {
			t.Fatalf("GET %s X-Content-Type-Options=%q", path, got)
		}
		contentType := rec.Header().Get("Content-Type")
		if !accept(strings.ToLower(contentType)) {
			t.Fatalf("GET %s Content-Type=%q", path, contentType)
		}
	}
	for _, path := range jsPaths {
		check(path, func(contentType string) bool { return strings.Contains(contentType, "javascript") })
	}
	for _, path := range cssPaths {
		check(path, func(contentType string) bool { return strings.HasPrefix(contentType, "text/css") })
	}

	// The same static/SPA route must be 404 on the LAN device listener.
	rec := httptest.NewRecorder()
	s.ServeHTTP(rec, httptest.NewRequest("GET", "/", nil))
	if rec.Code != 404 {
		t.Fatalf("LAN GET / status=%d body=%s", rec.Code, rec.Body.String())
	}

	// Device API is unavailable on loopback admin HTTP.
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, loopbackRequest("GET", "/v1/projects"))
	if rec.Code != 404 {
		t.Fatalf("admin GET /v1/projects status=%d body=%s", rec.Code, rec.Body.String())
	}
}
