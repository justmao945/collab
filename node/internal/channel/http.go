package channel

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"

	"github.com/coder/websocket"
)

// NewHTTPHandler serves GET /healthz and the sealed WebSocket endpoint
// GET /n/<nodeId>. Plaintext /v1/* and every other path return 404.
func NewHTTPHandler(ctx context.Context, server *Server, version string) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			http.NotFound(w, r)
			return
		}
		if r.URL.Path == "/healthz" {
			w.Header().Set("Content-Type", "application/json; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusOK)
			raw, _ := json.Marshal(map[string]string{"status": "ok", "version": version})
			_, _ = w.Write(append(raw, '\n'))
			return
		}
		rest, ok := strings.CutPrefix(r.URL.Path, "/n/")
		if !ok || rest == "" || strings.Contains(rest, "/") {
			http.NotFound(w, r)
			return
		}
		ws, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		sctx := WithHost(ctx, r.Host)
		_ = server.ServeApp(sctx, WrapWebSocket(ws))
	})
}
