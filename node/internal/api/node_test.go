package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestSingleDeviceListenerRoutesAndSecurityHeaders(t *testing.T) {
	s := &Node{}

	rec := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/healthz", nil)
	s.ServeHTTP(rec, req)
	if rec.Code != 200 {
		t.Fatalf("healthz status=%d body=%s", rec.Code, rec.Body.String())
	}
	if ct := rec.Header().Get("Content-Type"); !strings.Contains(ct, "application/json") {
		t.Fatalf("healthz content-type=%q", ct)
	}
	for header, want := range map[string]string{
		"X-Content-Type-Options": "nosniff",
		"Referrer-Policy":        "no-referrer",
		"X-Frame-Options":        "DENY",
		"Cache-Control":          "no-store",
	} {
		if got := rec.Header().Get(header); got != want {
			t.Fatalf("%s=%q, want %q", header, got, want)
		}
	}

	rec = httptest.NewRecorder()
	s.ServeHTTP(rec, httptest.NewRequest("POST", "/healthz", nil))
	if rec.Code != 405 {
		t.Fatalf("POST /healthz status=%d body=%s", rec.Code, rec.Body.String())
	}

	// There is no web console, config listener, or legacy admin surface.
	for _, path := range []string{
		"/", "/index.html", "/assets/app.js",
		"/config/api/overview", "/config/api/settings", "/config/api/providers",
		"/admin/api/overview", "/admin/api/settings", "/v1/catalog", "/v1/pairing",
	} {
		rec = httptest.NewRecorder()
		s.ServeHTTP(rec, httptest.NewRequest("GET", path, nil))
		want := 404
		if strings.HasPrefix(path, "/v1/") {
			want = 401
		}
		if rec.Code != want {
			t.Fatalf("unauthenticated GET %s status=%d want=%d body=%s", path, rec.Code, want, rec.Body.String())
		}
	}
}

func TestPairingCodeExpiryRefreshAndTTL(t *testing.T) {
	pm := newPairingManager(time.Minute)
	now := time.Unix(1800000000, 0)
	pm.now = func() time.Time { return now }

	first := pm.CreateFresh()
	if first.Code == "" || !first.ExpiresAt.Equal(now.Add(time.Minute)) {
		t.Fatalf("first pairing code = %+v", first)
	}
	second := pm.CreateFresh()
	if second.Code == first.Code {
		t.Fatal("refresh did not rotate pairing code")
	}
	if pm.Consume(first.Code) {
		t.Fatal("replaced pairing code accepted")
	}
	if !pm.Consume(second.Code) {
		t.Fatal("fresh pairing code rejected")
	}
	if pm.Consume(second.Code) {
		t.Fatal("pairing code accepted twice")
	}

	expiring := pm.CreateFresh()
	now = now.Add(2 * time.Minute)
	if pm.Consume(expiring.Code) {
		t.Fatal("expired pairing code accepted")
	}

	pm.SetTTL(30 * time.Second)
	updated := pm.CreateFresh()
	if !updated.ExpiresAt.Equal(now.Add(30 * time.Second)) {
		t.Fatalf("ttl update not applied: %+v", updated)
	}
}

func TestTerminalPairingQRPayloadAndPairFlow(t *testing.T) {
	env := newTestEnv(t)
	first, err := env.node.CreatePairingCode()
	if err != nil {
		t.Fatalf("create pairing code: %v", err)
	}
	if first.Code == "" || first.Payload == "" || !first.ExpiresAt.After(time.Now()) {
		t.Fatalf("unexpected pairing result: %+v", first)
	}
	lines := strings.Split(strings.TrimSpace(first.QR), "\n")
	if len(lines) < 10 || !strings.Contains(first.QR, "█") ||
		(!strings.Contains(first.QR, "▀") && !strings.Contains(first.QR, "▄")) {
		t.Fatalf("terminal QR does not look like a compact Unicode QR:\n%s", first.QR)
	}
	if !strings.HasPrefix(first.Payload, `{"v":1,"origin":`) {
		t.Fatalf("payload field order = %q", first.Payload)
	}
	var payload qrPayload
	if err := json.Unmarshal([]byte(first.Payload), &payload); err != nil {
		t.Fatalf("decode payload: %v", err)
	}
	if payload.V != 1 || payload.Origin != env.settings.PublicOrigin || payload.Code != first.Code || payload.Name != "test node" {
		t.Fatalf("pairing payload = %+v, want origin=%q code=%q name=test node", payload, env.settings.PublicOrigin, first.Code)
	}
	var fields map[string]any
	if err := json.Unmarshal([]byte(first.Payload), &fields); err != nil || len(fields) != 4 {
		t.Fatalf("payload fields = %v, err=%v", fields, err)
	}
	for _, forbidden := range []string{"spki", "https://", "token", "apiKey"} {
		if strings.Contains(first.Payload, forbidden) {
			t.Fatalf("pairing payload contains %q: %s", forbidden, first.Payload)
		}
	}

	// Printing a fresh QR replaces the prior one-time code.
	second, err := env.node.CreatePairingCode()
	if err != nil {
		t.Fatalf("refresh pairing code: %v", err)
	}
	if second.Code == first.Code {
		t.Fatal("refreshed pairing code reused old code")
	}
	status, raw := env.do("POST", "/v1/pair", map[string]string{"code": first.Code, "deviceName": "phone"})
	if status != 401 {
		t.Fatalf("old pairing code status=%d body=%s", status, raw)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": second.Code, "deviceName": "phone"})
	if status != 200 {
		t.Fatalf("pair status=%d body=%s", status, raw)
	}
	var response map[string]any
	if err := json.Unmarshal(raw, &response); err != nil {
		t.Fatalf("decode pair response: %v", err)
	}
	if len(response) != 3 || response["nodeName"] != "test node" ||
		response["deviceId"] == "" || response["deviceToken"] == "" {
		t.Fatalf("pair response = %s", raw)
	}
	if _, ok := response["configToken"]; ok {
		t.Fatalf("legacy config token leaked in pair response: %s", raw)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": second.Code, "deviceName": "phone"})
	if status != 401 {
		t.Fatalf("reused pairing code status=%d body=%s", status, raw)
	}
	_ = http.StatusOK
}
