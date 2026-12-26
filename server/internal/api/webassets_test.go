package api

import (
	"net/http/httptest"
	"strings"
	"testing"
)

func TestEmbeddedAdminAssetsServedWithJavascriptAndCSSMimeTypes(t *testing.T) {
	s := &Server{}
	index := httptest.NewRecorder()
	s.ServeHTTP(index, httptest.NewRequest("GET", "/", nil))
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
		s.ServeHTTP(rec, httptest.NewRequest("GET", path, nil))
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
}
