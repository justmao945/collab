package channel

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
)

var hopByHopHeaders = map[string]bool{
	"Connection":        true,
	"Keep-Alive":        true,
	"Transfer-Encoding": true,
	"Upgrade":           true,
	"Content-Length":    true,
}

// IsHopByHopHeader reports whether name is one of the headers dropped in both
// directions of the sealed request envelope.
func IsHopByHopHeader(name string) bool {
	return hopByHopHeaders[http.CanonicalHeaderKey(name)]
}

type responseRecorder struct {
	header      http.Header
	status      int
	wroteHeader bool
	buf         bytes.Buffer
	limit       int64
	overflow    bool
}

func (r *responseRecorder) Header() http.Header { return r.header }

func (r *responseRecorder) WriteHeader(code int) {
	if r.wroteHeader {
		return
	}
	r.status = code
	r.wroteHeader = true
}

func (r *responseRecorder) Write(p []byte) (int, error) {
	if !r.wroteHeader {
		r.WriteHeader(http.StatusOK)
	}
	if r.overflow {
		return len(p), nil
	}
	if int64(r.buf.Len())+int64(len(p)) > r.limit {
		r.overflow = true
		r.buf.Reset()
		return len(p), nil
	}
	return r.buf.Write(p)
}

func errorResponseJSON(id string, status int, code, message string) []byte {
	body, _ := json.Marshal(map[string]any{"error": map[string]string{"code": code, "message": message}})
	raw, _ := EncodeResponse(Response{
		ID:     id,
		Status: status,
		Headers: map[string]string{
			"Content-Type": "application/json; charset=utf-8",
		},
		Body: body,
	})
	if raw == nil {
		return []byte(`{"id":"invalid"}`)
	}
	return raw
}

func (ss *ServerSession) runRequest(ctx context.Context, host string, req Request) (resp Response) {
	limit := ss.server.responseLimit()
	rec := &responseRecorder{header: http.Header{}, limit: limit}
	defer func() {
		if v := recover(); v != nil {
			if ss.server.Logf != nil {
				ss.server.Logf("error", "channel", "request handler panic")
			}
			resp = Response{
				ID:     req.ID,
				Status: http.StatusInternalServerError,
				Headers: map[string]string{
					"Content-Type": "application/json; charset=utf-8",
				},
				Body: []byte(`{"error":{"code":"internal_error","message":"internal error"}}`),
			}
		}
	}()
	var body io.Reader = http.NoBody
	if len(req.Body) > 0 {
		body = bytes.NewReader(req.Body)
	}
	r, err := http.NewRequestWithContext(ctx, req.Method, req.Path, body)
	if err != nil {
		return Response{
			ID:     req.ID,
			Status: http.StatusBadRequest,
			Headers: map[string]string{
				"Content-Type": "application/json; charset=utf-8",
			},
			Body: []byte(`{"error":{"code":"invalid_request","message":"invalid request"}}`),
		}
	}
	r.RequestURI = req.Path
	if host != "" {
		r.Host = host
	}
	for k, v := range req.Headers {
		if IsHopByHopHeader(k) || strings.EqualFold(k, "Host") {
			continue
		}
		r.Header.Set(k, v)
	}
	if ss.server.Handler == nil {
		rec.WriteHeader(http.StatusInternalServerError)
		_, _ = rec.Write([]byte(`{"error":{"code":"internal_error","message":"no handler"}}`))
	} else {
		ss.server.Handler.ServeHTTP(rec, r)
	}
	if rec.overflow {
		body, _ := json.Marshal(map[string]any{"error": map[string]string{
			"code": "internal_error", "message": "response body exceeds size limit",
		}})
		return Response{
			ID:      req.ID,
			Status:  http.StatusInternalServerError,
			Headers: map[string]string{"Content-Type": "application/json; charset=utf-8"},
			Body:    body,
		}
	}
	status := rec.status
	if status == 0 {
		status = http.StatusOK
	}
	headers := make(map[string]string, len(rec.header))
	for k, vals := range rec.header {
		if IsHopByHopHeader(k) {
			continue
		}
		headers[k] = strings.Join(vals, ", ")
	}
	return Response{ID: req.ID, Status: status, Headers: headers, Body: rec.buf.Bytes()}
}
