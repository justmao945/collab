package channel

import (
	"encoding/json"
	"fmt"
	"strings"
	"unicode"
	"unicode/utf8"
)

// Request is one plaintext App->Node sealed request.
type Request struct {
	ID      string
	Method  string
	Path    string
	Headers map[string]string
	Body    []byte
}

// Response is one plaintext Node->App sealed response.
type Response struct {
	ID      string
	Status  int
	Headers map[string]string
	Body    []byte
}

type wireRequest struct {
	ID      string            `json:"id"`
	Method  string            `json:"method"`
	Path    string            `json:"path"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body,omitempty"`
}

type wireResponse struct {
	ID      string            `json:"id"`
	Status  int               `json:"status"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body,omitempty"`
}

func validRequestID(id string) bool {
	if !utf8.ValidString(id) {
		return false
	}
	n := utf8.RuneCountInString(id)
	if n < 1 || n > 64 {
		return false
	}
	for _, r := range id {
		if unicode.IsControl(r) {
			return false
		}
	}
	return true
}

func isToken(s string) bool {
	if s == "" {
		return false
	}
	for i := range len(s) {
		c := s[i]
		if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			continue
		}
		switch c {
		case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~':
		default:
			return false
		}
	}
	return true
}

func validHeaders(h map[string]string) error {
	for k, v := range h {
		if !isToken(k) {
			return fmt.Errorf("%w: invalid header name", ErrBadFrame)
		}
		if strings.ContainsAny(v, "\r\n") {
			return fmt.Errorf("%w: invalid header value", ErrBadFrame)
		}
	}
	return nil
}

// EncodeRequest serializes a request envelope to plaintext JSON.
func EncodeRequest(req Request) ([]byte, error) {
	if !validRequestID(req.ID) {
		return nil, fmt.Errorf("%w: id must be 1-64 characters", ErrBadFrame)
	}
	if !isToken(req.Method) || len(req.Method) > 16 {
		return nil, fmt.Errorf("%w: invalid method", ErrBadFrame)
	}
	if !validPath(req.Path) {
		return nil, fmt.Errorf("%w: invalid path", ErrBadFrame)
	}
	if err := validHeaders(req.Headers); err != nil {
		return nil, err
	}
	headers := req.Headers
	if headers == nil {
		headers = map[string]string{}
	}
	w := wireRequest{ID: req.ID, Method: req.Method, Path: req.Path, Headers: headers}
	if len(req.Body) > 0 {
		w.Body = EncodeB64(req.Body)
	}
	return json.Marshal(w)
}

// DecodeRequest parses and validates a request envelope.
func DecodeRequest(raw []byte) (Request, error) {
	var w wireRequest
	if err := json.Unmarshal(raw, &w); err != nil {
		return Request{}, fmt.Errorf("%w: request JSON", ErrBadFrame)
	}
	if !validRequestID(w.ID) {
		return Request{}, fmt.Errorf("%w: id must be 1-64 characters", ErrBadFrame)
	}
	if !isToken(w.Method) || len(w.Method) > 16 {
		return Request{}, fmt.Errorf("%w: invalid method", ErrBadFrame)
	}
	if !validPath(w.Path) {
		return Request{}, fmt.Errorf("%w: invalid path", ErrBadFrame)
	}
	if err := validHeaders(w.Headers); err != nil {
		return Request{}, err
	}
	var body []byte
	if w.Body != "" {
		var err error
		if body, err = DecodeB64(w.Body); err != nil {
			return Request{}, fmt.Errorf("%w: request body", ErrBadFrame)
		}
	}
	return Request{ID: w.ID, Method: w.Method, Path: w.Path, Headers: w.Headers, Body: body}, nil
}

func validPath(p string) bool {
	if p == "" || len(p) > 1<<16 || p[0] != '/' {
		return false
	}
	for _, r := range p {
		if unicode.IsControl(r) || r == '#' {
			return false
		}
	}
	return true
}

// EncodeResponse serializes a response envelope to plaintext JSON.
func EncodeResponse(resp Response) ([]byte, error) {
	if !validRequestID(resp.ID) {
		return nil, fmt.Errorf("%w: invalid response id", ErrBadFrame)
	}
	if resp.Status < 100 || resp.Status > 599 {
		return nil, fmt.Errorf("%w: invalid status", ErrBadFrame)
	}
	if err := validHeaders(resp.Headers); err != nil {
		return nil, err
	}
	headers := resp.Headers
	if headers == nil {
		headers = map[string]string{}
	}
	w := wireResponse{ID: resp.ID, Status: resp.Status, Headers: headers}
	if len(resp.Body) > 0 {
		w.Body = EncodeB64(resp.Body)
	}
	return json.Marshal(w)
}

// DecodeResponse parses and validates a response envelope.
func DecodeResponse(raw []byte) (Response, error) {
	var w wireResponse
	if err := json.Unmarshal(raw, &w); err != nil {
		return Response{}, fmt.Errorf("%w: response JSON", ErrBadFrame)
	}
	if !validRequestID(w.ID) {
		return Response{}, fmt.Errorf("%w: invalid response id", ErrBadFrame)
	}
	if w.Status < 100 || w.Status > 599 {
		return Response{}, fmt.Errorf("%w: invalid status", ErrBadFrame)
	}
	if err := validHeaders(w.Headers); err != nil {
		return Response{}, err
	}
	var body []byte
	if w.Body != "" {
		var err error
		if body, err = DecodeB64(w.Body); err != nil {
			return Response{}, fmt.Errorf("%w: response body", ErrBadFrame)
		}
	}
	return Response{ID: w.ID, Status: w.Status, Headers: w.Headers, Body: body}, nil
}
