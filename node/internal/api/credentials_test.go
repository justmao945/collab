package api

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"collab/node/internal/provider"
	"collab/node/internal/store"
)

type providerRoundTripFunc func(*http.Request) (*http.Response, error)

func (f providerRoundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestProviderCredentialsNeverAppearInWorkerLogsEventsOrAPIs(t *testing.T) {
	const secret = "collab-test-secret-key-value"
	transport := providerRoundTripFunc(func(req *http.Request) (*http.Response, error) {
		if req.Header.Get("Authorization") != "Bearer "+secret {
			return nil, io.ErrUnexpectedEOF
		}
		return &http.Response{
			StatusCode: 401,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"error":{"message":"provider rejected key ` + secret + `"}}`)),
			Request:    req,
		}, nil
	})
	env := newTestEnvWithStreamerFactory(t, func(st *store.Store) provider.Streamer {
		return provider.NewWithKeyLookup(storeProviderKeyLookup(st), &http.Client{Transport: transport})
	})
	token := env.pairDevice("cred-phone")
	status, raw := env.authedReq(token, "PUT", providersPath+"/opencode-go/key", map[string]any{"apiKey": secret})
	if status != 200 || strings.Contains(string(raw), secret) {
		t.Fatalf("save provider key = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/profiles", map[string]any{
		"name": "Cred Worker", "slug": "cred-worker", "modelAlias": "m1", "effort": "low",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create profile = %d %s", status, raw)
	}
	profile := decodeJSON[map[string]any](t, raw)
	status, raw = env.do("POST", "/v1/workers", map[string]any{
		"requestId": "cred-worker-1", "projectId": "demo", "profileId": profile["id"], "brief": "trigger failure",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create worker = %d %s", status, raw)
	}
	workerID := decodeJSON[struct {
		ID string `json:"id"`
	}](t, raw).ID
	var final map[string]any
	waitFor(t, 8*time.Second, "credential test worker failed", func() bool {
		st, body := env.do("GET", "/v1/workers/"+workerID, nil, withBearer(token))
		if st != 200 {
			return false
		}
		_ = json.Unmarshal(body, &final)
		return final["status"] == "failed"
	})
	errorText, _ := final["error"].(string)
	if !strings.Contains(errorText, "provider rejected key [redacted]") || strings.Contains(errorText, secret) {
		t.Fatalf("worker error not safely redacted: %q", errorText)
	}
	for _, target := range []struct {
		method string
		path   string
	}{
		{"GET", "/v1/workers/" + workerID},
		{"GET", "/v1/workers"},
		{"GET", "/v1/events"},
		{"GET", providersPath},
		{"GET", "/v1/node"},
		{"GET", "/v1/models"},
		{"GET", "/v1/projects"},
		{"GET", "/v1/profiles"},
		{"GET", "/v1/devices"},
		{"GET", "/v1/logs?limit=100"},
	} {
		status, body := env.authedReq(token, target.method, target.path, nil)
		if status != 200 {
			t.Fatalf("%s %s = %d %s", target.method, target.path, status, body)
		}
		if strings.Contains(string(body), secret) {
			t.Fatalf("credential leaked in %s: %s", target.path, body)
		}
	}
	// Removed routes must not exist and must not leak credentials either.
	for _, path := range []string{"/v1/catalog", "/config/api/providers", "/config/api/overview"} {
		status, body := env.do("GET", path, nil, withBearer(token))
		if status != 404 {
			t.Fatalf("removed GET %s = %d %s", path, status, body)
		}
		if strings.Contains(string(body), secret) {
			t.Fatalf("credential leaked in removed route %s: %s", path, body)
		}
	}
	status, raw = env.authedReq(token, "DELETE", providersPath+"/opencode-go/key", nil)
	if status != 200 || strings.Contains(string(raw), secret) {
		t.Fatalf("clear provider key = %d %s", status, raw)
	}
}
