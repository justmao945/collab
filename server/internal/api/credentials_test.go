package api

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"collab/server/internal/provider"
)

type providerRoundTripFunc func(*http.Request) (*http.Response, error)

func (f providerRoundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestProviderCredentialsNeverAppearInWorkerLogsEventsOrAPIs(t *testing.T) {
	const secret = "collab-test-secret-key-value"
	streamer := provider.New(map[string]string{"opencode-go": secret}, &http.Client{Transport: providerRoundTripFunc(func(req *http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: 401,
			Header:     http.Header{"Content-Type": []string{"application/json"}},
			Body:       io.NopCloser(strings.NewReader(`{"error":{"message":"provider rejected key ` + secret + `"}}`)),
			Request:    req,
		}, nil
	})})
	env := newTestEnvWithStreamer(t, streamer)
	token := env.pairDevice("cred-phone")
	status, raw := env.do("POST", "/v1/profiles", map[string]any{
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
		path  string
		admin bool
	}{
		{"/v1/workers/" + workerID, false},
		{"/v1/workers", false},
		{"/v1/events", false},
		{"/admin/api/settings", true},
		{"/admin/api/logs?limit=100", true},
	} {
		var status int
		var body []byte
		if target.admin {
			status, body = env.adminReq("GET", target.path, nil)
		} else {
			status, body = env.do("GET", target.path, nil, withBearer(token))
		}
		if status != 200 {
			t.Fatalf("GET %s = %d %s", target.path, status, body)
		}
		if strings.Contains(string(body), secret) {
			t.Fatalf("credential leaked in %s: %s", target.path, body)
		}
	}
}
