package webassets

import (
	"io/fs"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestServeEmbeddedAssetsUseCorrectMimeTypes(t *testing.T) {
	entries, err := fs.ReadDir(distFS, "dist/assets")
	if err != nil {
		t.Fatalf("read embedded assets: %v", err)
	}
	var jsPath, cssPath string
	for _, entry := range entries {
		name := entry.Name()
		switch {
		case strings.HasSuffix(name, ".js"):
			jsPath = "/assets/" + name
		case strings.HasSuffix(name, ".css"):
			cssPath = "/assets/" + name
		}
	}
	if jsPath == "" || cssPath == "" {
		t.Fatalf("embedded dist/assets missing built JS or CSS: js=%q css=%q", jsPath, cssPath)
	}

	for _, tc := range []struct {
		name       string
		path       string
		acceptType func(string) bool
	}{
		{
			name: "javascript",
			path: jsPath,
			acceptType: func(contentType string) bool {
				return strings.Contains(strings.ToLower(contentType), "javascript")
			},
		},
		{
			name: "css",
			path: cssPath,
			acceptType: func(contentType string) bool {
				return strings.HasPrefix(strings.ToLower(contentType), "text/css")
			},
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			rec := httptest.NewRecorder()
			Serve(rec, httptest.NewRequest("GET", tc.path, nil))
			if rec.Code != 200 {
				t.Fatalf("GET %s status=%d body=%s", tc.path, rec.Code, rec.Body.String())
			}
			contentType := rec.Header().Get("Content-Type")
			if !tc.acceptType(contentType) {
				t.Fatalf("GET %s Content-Type=%q, body prefix=%q", tc.path, contentType, rec.Body.String()[:min(40, rec.Body.Len())])
			}
			if rec.Body.Len() < 100 {
				t.Fatalf("GET %s body too short: %d bytes", tc.path, rec.Body.Len())
			}
		})
	}
}
