// Package webassets embeds the built React admin SPA.
package webassets

import (
	"bytes"
	"embed"
	"io/fs"
	"mime"
	"net/http"
	"path"
	"strings"
	"time"
)

//go:embed all:dist
var distFS embed.FS

func content(path string) ([]byte, string, bool) {
	sub, err := fs.Sub(distFS, "dist")
	if err != nil {
		return nil, "", false
	}
	if path == "" || path == "." || path == "/" {
		path = "index.html"
	}
	path = strings.TrimPrefix(path, "/")
	if !fs.ValidPath(path) || strings.Contains(path, "..") {
		path = "index.html"
	}
	data, err := fs.ReadFile(sub, path)
	if err != nil {
		data, err = fs.ReadFile(sub, "index.html")
		if err != nil {
			return nil, "", false
		}
		path = "index.html"
	}
	ctype := mime.TypeByExtension(filepathExt(path))
	if ctype == "" {
		ctype = "application/octet-stream"
	}
	if strings.HasSuffix(path, ".html") {
		ctype = "text/html; charset=utf-8"
	}
	return data, ctype, true
}

func filepathExt(name string) string {
	for i := len(name) - 1; i >= 0; i-- {
		if name[i] == '.' {
			return name[i:]
		}
		if name[i] == '/' {
			break
		}
	}
	return ""
}

// Serve serves an embedded asset, falling back to index.html for SPA routes.
func Serve(w http.ResponseWriter, r *http.Request) {
	clean := path.Clean("/" + r.URL.Path)
	data, ctype, ok := content(clean)
	if !ok {
		http.Error(w, "web admin assets are not built", http.StatusInternalServerError)
		return
	}
	if strings.HasPrefix(clean, "/assets/") {
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
	} else {
		w.Header().Set("Cache-Control", "no-cache")
	}
	w.Header().Set("Content-Type", ctype)
	http.ServeContent(w, r, clean, time.Time{}, bytes.NewReader(data))
}
