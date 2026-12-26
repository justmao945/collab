package api

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func decodeProviderStatus(t *testing.T, raw []byte, wantID, wantName string, wantConfigured bool, secrets ...string) {
	t.Helper()
	var fields map[string]any
	if err := json.Unmarshal(raw, &fields); err != nil {
		t.Fatalf("decode provider status %s: %v", raw, err)
	}
	if len(fields) != 3 {
		t.Fatalf("provider status fields = %v, want id/name/configured only", fields)
	}
	if fields["id"] != wantID || fields["name"] != wantName || fields["configured"] != wantConfigured {
		t.Fatalf("provider status = %v, want id=%s name=%s configured=%v", fields, wantID, wantName, wantConfigured)
	}
	if _, ok := fields["source"]; ok {
		t.Fatalf("provider status must not include source: %v", fields)
	}
	for _, secret := range secrets {
		if strings.Contains(string(raw), secret) {
			t.Fatalf("provider response leaked secret %q: %s", secret, raw)
		}
	}
}

func getProviderStatuses(t *testing.T, env *testEnv, token string, secrets ...string) ([]providerStatusResponse, []byte) {
	t.Helper()
	status, raw := env.authedReq(token, "GET", providersPath, nil)
	if status != 200 {
		t.Fatalf("GET providers = %d %s", status, raw)
	}
	var top map[string]json.RawMessage
	if err := json.Unmarshal(raw, &top); err != nil {
		t.Fatal(err)
	}
	if len(top) != 1 || top["providers"] == nil {
		t.Fatalf("GET providers top-level = %v", top)
	}
	var entries struct {
		Providers []map[string]any `json:"providers"`
	}
	if err := json.Unmarshal(raw, &entries); err != nil {
		t.Fatalf("decode providers %s: %v", raw, err)
	}
	if len(entries.Providers) != 2 {
		t.Fatalf("providers = %v", entries.Providers)
	}
	for _, entry := range entries.Providers {
		if len(entry) != 3 {
			t.Fatalf("provider entry fields = %v", entry)
		}
		if _, ok := entry["id"].(string); !ok {
			t.Fatalf("provider id missing: %v", entry)
		}
		if _, ok := entry["name"].(string); !ok {
			t.Fatalf("provider name missing: %v", entry)
		}
		if _, ok := entry["configured"].(bool); !ok {
			t.Fatalf("provider configured missing: %v", entry)
		}
		if _, ok := entry["source"]; ok {
			t.Fatalf("provider entry must not include source: %v", entry)
		}
	}
	for _, secret := range secrets {
		if strings.Contains(string(raw), secret) {
			t.Fatalf("GET providers leaked secret %q: %s", secret, raw)
		}
	}
	return decodeJSON[providersResponse](t, raw).Providers, raw
}

func TestProvidersListSaveClearPersistence(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("provider-phone")
	const (
		kimiSecret     = "kimi-api-key-secret-123456"
		kimiNewSecret  = "kimi-api-key-rotated-654321"
		opencodeSecret = "opencode-api-key-secret-777888"
	)
	initial, initialRaw := getProviderStatuses(t, env, token)
	if initial[0] != (providerStatusResponse{ID: "kimi-code", Name: "Kimi Code", Configured: false}) ||
		initial[1] != (providerStatusResponse{ID: "opencode-go", Name: "OpenCode Go", Configured: false}) {
		t.Fatalf("initial providers = %+v", initial)
	}
	if strings.Contains(string(initialRaw), "source") {
		t.Fatalf("initial providers included source: %s", initialRaw)
	}

	// PUT trims surrounding whitespace, stores the secret, and returns only status.
	status, raw := env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": "  " + kimiSecret + "  "})
	if status != 200 {
		t.Fatalf("PUT kimi key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "kimi-code", "Kimi Code", true, kimiSecret)
	if got, err := env.st.ProviderCredential("kimi-code"); err != nil || got != kimiSecret {
		t.Fatalf("stored kimi credential = %q err=%v", got, err)
	}
	afterKimi, _ := getProviderStatuses(t, env, token, kimiSecret)
	if !afterKimi[0].Configured || afterKimi[1].Configured {
		t.Fatalf("providers after kimi save = %+v", afterKimi)
	}

	status, raw = env.authedReq(token, "PUT", providersPath+"/opencode-go/key", map[string]any{"apiKey": opencodeSecret})
	if status != 200 {
		t.Fatalf("PUT opencode key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "opencode-go", "OpenCode Go", true, opencodeSecret)
	afterBoth, _ := getProviderStatuses(t, env, token, kimiSecret, opencodeSecret)
	if !afterBoth[0].Configured || !afterBoth[1].Configured {
		t.Fatalf("providers after both saves = %+v", afterBoth)
	}
	// A saved key must never appear in unrelated node CRUD responses.
	for _, endpoint := range []string{
		"/v1/node",
		"/v1/projects",
		"/v1/models",
		"/v1/profiles",
	} {
		status, body := env.authedReq(token, "GET", endpoint, nil)
		if status != 200 {
			t.Fatalf("GET %s = %d %s", endpoint, status, body)
		}
		if strings.Contains(string(body), kimiSecret) || strings.Contains(string(body), opencodeSecret) {
			t.Fatalf("GET %s leaked saved key: %s", endpoint, body)
		}
	}

	// Overwrite replaces the stored credential.
	status, raw = env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": kimiNewSecret})
	if status != 200 {
		t.Fatalf("PUT rotated kimi key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "kimi-code", "Kimi Code", true, kimiNewSecret, kimiSecret)
	if got, err := env.st.ProviderCredential("kimi-code"); err != nil || got != kimiNewSecret {
		t.Fatalf("rotated kimi credential = %q err=%v", got, err)
	}

	// DELETE clears the local credential and reports effective status.
	status, raw = env.authedReq(token, "DELETE", providersPath+"/kimi-code/key", nil)
	if status != 200 {
		t.Fatalf("DELETE kimi key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "kimi-code", "Kimi Code", false, kimiNewSecret)
	if _, err := env.st.ProviderCredential("kimi-code"); err != store.ErrNotFound {
		t.Fatalf("deleted kimi credential err = %v", err)
	}
	afterDelete, _ := getProviderStatuses(t, env, token, kimiNewSecret, opencodeSecret)
	if afterDelete[0].Configured || !afterDelete[1].Configured {
		t.Fatalf("providers after kimi delete = %+v", afterDelete)
	}
	// Repeating DELETE is idempotent.
	status, raw = env.authedReq(token, "DELETE", providersPath+"/kimi-code/key", nil)
	if status != 200 {
		t.Fatalf("repeat DELETE kimi key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "kimi-code", "Kimi Code", false)
	status, raw = env.authedReq(token, "DELETE", providersPath+"/opencode-go/key", nil)
	if status != 200 {
		t.Fatalf("DELETE opencode key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "opencode-go", "OpenCode Go", false, opencodeSecret)
	final, _ := getProviderStatuses(t, env, token, kimiSecret, kimiNewSecret, opencodeSecret)
	if final[0].Configured || final[1].Configured {
		t.Fatalf("providers after clear all = %+v", final)
	}
}

func TestProvidersValidationAuthAndSingleListener(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("provider-phone")
	const unauthorizedSecret = "must-not-be-stored-missing-auth"

	// Unknown providers and malformed paths.
	for _, tc := range []struct {
		method, path string
		body         any
	}{
		{"PUT", providersPath + "/acme/key", map[string]any{"apiKey": "x"}},
		{"DELETE", providersPath + "/acme/key", nil},
		{"GET", providersPath + "/acme/key", nil},
	} {
		status, raw := env.authedReq(token, tc.method, tc.path, tc.body)
		if status != 404 || !strings.Contains(string(raw), `"code":"provider_not_found"`) {
			t.Fatalf("%s %s = %d %s", tc.method, tc.path, status, raw)
		}
	}
	for _, path := range []string{
		providersPath + "/kimi-code",
		providersPath + "/kimi-code/keys",
		providersPath + "/--/key",
		providersPath + "/../key",
	} {
		status, raw := env.authedReq(token, "GET", path, nil)
		if status != 404 {
			t.Fatalf("GET %s = %d %s", path, status, raw)
		}
	}

	// Wrong methods.
	for _, tc := range []struct {
		method, path string
		body         any
	}{
		{"POST", providersPath, map[string]any{}},
		{"GET", providersPath + "/kimi-code/key", nil},
		{"POST", providersPath + "/kimi-code/key", map[string]any{"apiKey": "x"}},
	} {
		status, raw := env.authedReq(token, tc.method, tc.path, tc.body)
		if status != 405 || !strings.Contains(string(raw), `"code":"method_not_allowed"`) {
			t.Fatalf("%s %s = %d %s", tc.method, tc.path, status, raw)
		}
	}

	// Invalid bodies and empty/whitespace/oversize keys.
	for _, body := range []any{
		"{",
		map[string]any{},
		map[string]any{"apiKey": ""},
		map[string]any{"apiKey": "   \t  "},
		map[string]any{"apiKey": "line\nbreak"},
		map[string]any{"apiKey": "carriage\rreturn"},
	} {
		status, raw := env.authedReq(token, "PUT", providersPath+"/kimi-code/key", body)
		if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) {
			t.Fatalf("PUT invalid body %#v = %d %s", body, status, raw)
		}
	}
	oversize := strings.Repeat("z", provider.MaxProviderKeyBytes+1)
	status, raw := env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": oversize})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) || strings.Contains(string(raw), oversize) {
		t.Fatalf("PUT oversize key = %d %s", status, raw)
	}
	if configured, err := env.st.ProviderCredentialIDs(); err != nil || len(configured) != 0 {
		t.Fatalf("invalid input stored credentials: %v err=%v", configured, err)
	}

	// Missing or invalid bearer tokens are rejected for every provider method.
	for _, tc := range []struct {
		method, path string
		body         any
	}{
		{"GET", providersPath, nil},
		{"PUT", providersPath + "/kimi-code/key", map[string]any{"apiKey": unauthorizedSecret}},
		{"DELETE", providersPath + "/kimi-code/key", nil},
	} {
		for _, opts := range [][]func(*http.Request){
			nil,
			{withBearer("wrong-token")},
		} {
			status, raw := env.do(tc.method, tc.path, tc.body, opts...)
			if status != 401 || !strings.Contains(string(raw), `"code":"unauthorized"`) || strings.Contains(string(raw), unauthorizedSecret) {
				t.Fatalf("unauthorized %s %s = %d %s", tc.method, tc.path, status, raw)
			}
		}
	}

	// Legacy local config and admin routes are gone on the single listener.
	for _, path := range []string{
		"/config/api/providers", "/config/api/settings",
		"/admin/api/providers", "/admin/api/overview",
		"/v1/catalog",
	} {
		for _, method := range []string{"GET", "PUT", "DELETE"} {
			status, raw := env.do(method, path, nil, withBearer(token))
			if status != 404 {
				t.Fatalf("legacy %s %s = %d %s", method, path, status, raw)
			}
			if strings.Contains(string(raw), unauthorizedSecret) {
				t.Fatalf("legacy route %s leaked secret: %s", path, raw)
			}
		}
	}

	if configured, err := env.st.ProviderCredentialIDs(); err != nil || len(configured) != 0 {
		t.Fatalf("rejected requests stored credentials: %v err=%v", configured, err)
	}
	status, raw = env.authedReq(token, "GET", "/v1/logs?limit=100", nil)
	if status != 200 || strings.Contains(string(raw), unauthorizedSecret) {
		t.Fatalf("logs leaked rejected secret: status=%d body=%s", status, raw)
	}
}

func TestProviderKeyStorageErrorsAreSafe(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("provider-phone")
	const oldSecret = "stored-old-provider-secret-111"
	const newSecret = "replacement-provider-secret-222"
	status, raw := env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": oldSecret})
	if status != 200 {
		t.Fatalf("initial save = %d %s", status, raw)
	}
	keyPath := filepath.Join(env.runtime.DataDir, "credentials.key")
	originalKey, err := os.ReadFile(keyPath)
	if err != nil || len(originalKey) != 32 {
		t.Fatalf("read credentials.key len=%d err=%v", len(originalKey), err)
	}
	assertStorageError := func(label string, status int, raw []byte) {
		t.Helper()
		if status != 500 || !strings.Contains(string(raw), `"code":"credentials_unavailable"`) ||
			!strings.Contains(string(raw), "provider credential encryption key is unavailable or invalid") {
			t.Fatalf("%s = %d %s", label, status, raw)
		}
		for _, secret := range []string{oldSecret, newSecret} {
			if strings.Contains(string(raw), secret) {
				t.Fatalf("%s leaked secret %q: %s", label, secret, raw)
			}
		}
	}

	// Missing key file: save fails explicitly and preserves stored ciphertext.
	if err := os.Remove(keyPath); err != nil {
		t.Fatal(err)
	}
	status, raw = env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": newSecret})
	assertStorageError("save with missing key", status, raw)
	status, raw = env.authedReq(token, "GET", providersPath, nil)
	if status != 200 || !strings.Contains(string(raw), `"id":"kimi-code","name":"Kimi Code","configured":true`) {
		t.Fatalf("providers status with missing key = %d %s", status, raw)
	}
	if err := os.WriteFile(keyPath, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := env.st.ProviderCredential("kimi-code"); err != nil || got != oldSecret {
		t.Fatalf("credential after missing-key save = %q err=%v", got, err)
	}

	// Wrong 32-byte key: explicit error, no overwrite.
	wrongKey := strings.Repeat("\x5a", 32)
	if err := os.WriteFile(keyPath, []byte(wrongKey), 0o600); err != nil {
		t.Fatal(err)
	}
	status, raw = env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": newSecret})
	assertStorageError("save with wrong key", status, raw)
	if err := os.WriteFile(keyPath, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := env.st.ProviderCredential("kimi-code"); err != nil || got != oldSecret {
		t.Fatalf("credential after wrong-key save = %q err=%v", got, err)
	}

	// Invalid key file length.
	if err := os.WriteFile(keyPath, originalKey[:16], 0o600); err != nil {
		t.Fatal(err)
	}
	status, raw = env.authedReq(token, "PUT", providersPath+"/kimi-code/key", map[string]any{"apiKey": newSecret})
	assertStorageError("save with invalid key", status, raw)
	if err := os.WriteFile(keyPath, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := env.st.ProviderCredential("kimi-code"); err != nil || got != oldSecret {
		t.Fatalf("credential after invalid-key save = %q err=%v", got, err)
	}

	// DELETE works even when the encryption key file is missing.
	if err := os.Remove(keyPath); err != nil {
		t.Fatal(err)
	}
	status, raw = env.authedReq(token, "DELETE", providersPath+"/kimi-code/key", nil)
	if status != 200 {
		t.Fatalf("clear with missing key = %d %s", status, raw)
	}
	decodeProviderStatus(t, raw, "kimi-code", "Kimi Code", false, oldSecret, newSecret)

	status, raw = env.authedReq(token, "GET", "/v1/logs?limit=100", nil)
	if status != 200 || strings.Contains(string(raw), oldSecret) || strings.Contains(string(raw), newSecret) {
		t.Fatalf("logs leaked provider secrets: %d %s", status, raw)
	}
}

type blockingAuthTransport struct {
	mu         sync.Mutex
	requests   int
	auths      []string
	blockFirst bool
	blocked    bool
	started    chan struct{}
	release    chan struct{}
}

func newBlockingAuthTransport() *blockingAuthTransport {
	return &blockingAuthTransport{
		blockFirst: true,
		started:    make(chan struct{}),
		release:    make(chan struct{}),
	}
}

func (t *blockingAuthTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	auth := req.Header.Get("Authorization")
	t.mu.Lock()
	index := t.requests
	t.requests++
	t.auths = append(t.auths, auth)
	shouldBlock := t.blockFirst && !t.blocked
	if shouldBlock {
		t.blocked = true
	}
	t.mu.Unlock()
	if shouldBlock {
		close(t.started)
		select {
		case <-t.release:
		case <-req.Context().Done():
			return nil, req.Context().Err()
		}
	}
	content := "first"
	if index > 0 {
		content = "done"
	}
	body := fmt.Sprintf("data: {\"choices\":[{\"delta\":{\"content\":%q}}]}\n\n"+
		"data: {\"choices\":[{\"delta\":null,\"finish_reason\":\"stop\"}]}\n\n"+
		"data: [DONE]\n\n", content)
	return &http.Response{
		StatusCode: 200,
		Header:     http.Header{"Content-Type": []string{"text/event-stream"}},
		Body:       io.NopCloser(strings.NewReader(body)),
		Request:    req,
	}, nil
}

func (t *blockingAuthTransport) snapshot() (int, []string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.requests, append([]string(nil), t.auths...)
}

func TestLocalProviderKeysDriveWorkerRoundsDynamicallyWithoutEnvFallback(t *testing.T) {
	const (
		envOpenCode = "env-opencode-secret-must-not-be-used"
		envKimi     = "env-kimi-secret-must-not-be-used"
		localKeyOne = "local-provider-key-one"
		localKeyTwo = "local-provider-key-two"
	)
	t.Setenv("COLLAB_OPENCODE_GO_API_KEY", envOpenCode)
	t.Setenv("COLLAB_KIMI_CODE_API_KEY", envKimi)
	transport := newBlockingAuthTransport()
	env := newTestEnvWithStreamerFactory(t, func(st *store.Store) provider.Streamer {
		return provider.NewWithKeyLookup(storeProviderKeyLookup(st), &http.Client{Transport: transport})
	})
	token := env.pairDevice("phone")

	// Environment provider keys are ignored; no local key means unconfigured.
	initial, initialRaw := getProviderStatuses(t, env, token, envOpenCode, envKimi)
	if initial[0].Configured || initial[1].Configured {
		t.Fatalf("environment keys reported as configured: %+v", initial)
	}
	if strings.Contains(string(initialRaw), "source") {
		t.Fatalf("providers response included source: %s", initialRaw)
	}
	profile := env.createProfile(token, map[string]any{
		"name": "Dynamic Key Profile", "slug": "dynamic-key-profile", "modelAlias": "m1", "effort": "low",
	})
	profileID, _ := profile["id"].(string)
	createWorker := func(requestID, brief string) string {
		t.Helper()
		status, raw := env.do("POST", "/v1/workers", map[string]any{
			"requestId": requestID, "projectId": "demo", "profileId": profileID, "brief": brief,
		}, withBearer(token))
		if status != 201 {
			t.Fatalf("create worker %s = %d %s", requestID, status, raw)
		}
		var created struct {
			ID string `json:"id"`
		}
		if err := json.Unmarshal(raw, &created); err != nil || created.ID == "" {
			t.Fatalf("decode worker %s: %s err=%v", requestID, raw, err)
		}
		return created.ID
	}
	waitTerminal := func(workerID string) (status, result, errText string) {
		t.Helper()
		waitFor(t, 8*time.Second, "worker "+workerID+" terminal", func() bool {
			rec, err := env.st.GetWorker(workerID)
			if err != nil {
				return false
			}
			return rec.Status == "idle" || rec.Status == "failed" || rec.Status == "dead"
		})
		rec, err := env.st.GetWorker(workerID)
		if err != nil {
			t.Fatal(err)
		}
		return rec.Status, rec.Result, rec.Error
	}

	// Missing local credential fails visibly without any provider request.
	missingID := createWorker("dyn-missing", "hello")
	missingStatus, missingResult, missingErr := waitTerminal(missingID)
	if missingStatus != "failed" || missingResult != "" || !strings.Contains(missingErr, "credentials") ||
		strings.Contains(missingErr, envOpenCode) || strings.Contains(missingErr, envKimi) {
		t.Fatalf("missing local key worker = %s %q %q", missingStatus, missingResult, missingErr)
	}
	if requests, _ := transport.snapshot(); requests != 0 {
		t.Fatalf("unconfigured worker made provider requests: %d", requests)
	}

	// Save key one, start a worker, block its first provider round, rotate the
	// key through the device API, steer the running worker, and release the round.
	// The steered next round must resolve key two without a restart.
	status, raw := env.authedReq(token, "PUT", providersPath+"/opencode-go/key", map[string]any{"apiKey": localKeyOne})
	if status != 200 {
		t.Fatalf("save key one = %d %s", status, raw)
	}
	steerID := createWorker("dyn-steer-worker", "wait for steer")
	select {
	case <-transport.started:
	case <-time.After(5 * time.Second):
		t.Fatal("provider request did not start")
	}
	status, raw = env.authedReq(token, "PUT", providersPath+"/opencode-go/key", map[string]any{"apiKey": localKeyTwo})
	if status != 200 {
		t.Fatalf("rotate key two = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/workers/"+steerID+"/steer", map[string]any{
		"requestId": "dyn-steer", "message": "continue with the new key",
	})
	if status != 200 {
		t.Fatalf("steer worker = %d %s", status, raw)
	}
	close(transport.release)
	steerStatus, steerResult, steerErr := waitTerminal(steerID)
	if steerStatus != "idle" || steerResult != "done" || steerErr != "" {
		t.Fatalf("steered worker = %s %q %q", steerStatus, steerResult, steerErr)
	}
	requests, auths := transport.snapshot()
	if requests != 2 || len(auths) != 2 || auths[0] != "Bearer "+localKeyOne || auths[1] != "Bearer "+localKeyTwo {
		t.Fatalf("provider requests=%d auths=%v", requests, auths)
	}
	status, raw = env.do("GET", "/v1/workers/"+steerID, nil, withBearer(token))
	if status != 200 || strings.Contains(string(raw), localKeyOne) || strings.Contains(string(raw), localKeyTwo) {
		t.Fatalf("worker response = %d %s", status, raw)
	}

	// Clearing the local key makes new Workers unconfigured again immediately.
	status, raw = env.authedReq(token, "DELETE", providersPath+"/opencode-go/key", nil)
	if status != 200 {
		t.Fatalf("clear key = %d %s", status, raw)
	}
	clearedID := createWorker("dyn-after-clear", "hello")
	clearedStatus, clearedResult, clearedErr := waitTerminal(clearedID)
	if clearedStatus != "failed" || clearedResult != "" || !strings.Contains(clearedErr, "credentials") {
		t.Fatalf("cleared-key worker = %s %q %q", clearedStatus, clearedResult, clearedErr)
	}
	if requestsAfter, _ := transport.snapshot(); requestsAfter != 2 {
		t.Fatalf("cleared-key worker made provider requests: %d", requestsAfter)
	}

	// No saved or ambient secret appears in provider, settings, or log APIs.
	for _, endpoint := range []string{providersPath, "/v1/node", "/v1/logs?limit=100"} {
		status, raw := env.authedReq(token, "GET", endpoint, nil)
		if status != 200 {
			t.Fatalf("GET %s = %d %s", endpoint, status, raw)
		}
		for _, secret := range []string{localKeyOne, localKeyTwo, envOpenCode, envKimi} {
			if strings.Contains(string(raw), secret) {
				t.Fatalf("GET %s leaked secret %q: %s", endpoint, secret, raw)
			}
		}
	}
}
