package api

import (
	"encoding/json"
	"strings"
	"testing"

	"collab/node/internal/model"
)

func TestCharacterLimitsUseUTF8Runes(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("cjk-phone")
	cjk := func(n int) string { return strings.Repeat("界", n) }

	// Node name: 100 CJK runes accepted, 101 rejected.
	status, raw := env.authedReq(token, "GET", "/v1/node", nil)
	if status != 200 {
		t.Fatalf("GET /v1/node = %d %s", status, raw)
	}
	var nodeSettings struct {
		NodeName     string         `json:"nodeName"`
		PublicOrigin string         `json:"publicOrigin"`
		Revision     int            `json:"revision"`
		Limits       map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(raw, &nodeSettings); err != nil {
		t.Fatal(err)
	}
	status, raw = env.authedReq(token, "PUT", "/v1/node", map[string]any{
		"nodeName": cjk(100), "publicOrigin": nodeSettings.PublicOrigin,
		"limits": nodeSettings.Limits, "revision": nodeSettings.Revision,
	})
	if status != 200 {
		t.Fatalf("100-rune CJK nodeName = %d %s", status, raw)
	}
	var updatedNode struct {
		NodeName string `json:"nodeName"`
		Revision int    `json:"revision"`
	}
	if err := json.Unmarshal(raw, &updatedNode); err != nil || updatedNode.NodeName != cjk(100) {
		t.Fatalf("CJK nodeName response = %s err=%v", raw, err)
	}
	status, raw = env.authedReq(token, "PUT", "/v1/node", map[string]any{
		"nodeName": cjk(101), "publicOrigin": nodeSettings.PublicOrigin,
		"limits": nodeSettings.Limits, "revision": updatedNode.Revision,
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) {
		t.Fatalf("101-rune CJK nodeName = %d %s", status, raw)
	}

	// Project name: 100 CJK runes accepted, 101 rejected.
	status, raw = env.authedReq(token, "POST", "/v1/projects", map[string]any{
		"id": "cjk-project", "name": cjk(100), "root": env.project, "maxWorkers": 1,
	})
	if status != 201 {
		t.Fatalf("100-rune CJK project name = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/projects", map[string]any{
		"id": "cjk-project-too-long", "name": cjk(101), "root": env.project, "maxWorkers": 1,
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_project"`) {
		t.Fatalf("101-rune CJK project name = %d %s", status, raw)
	}

	// Model name 100/101 and modelId 200/201 CJK runes.
	status, raw = env.authedReq(token, "POST", "/v1/models", map[string]any{
		"alias": "cjk-model", "name": cjk(100), "provider": "acme", "modelId": cjk(200),
		"efforts": []string{"low"}, "defaultEffort": "low",
	})
	if status != 201 {
		t.Fatalf("100-rune CJK model name and 200-rune CJK modelId = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/models", map[string]any{
		"alias": "cjk-model-name-too-long", "name": cjk(101), "provider": "acme", "modelId": "ok",
		"efforts": []string{"low"}, "defaultEffort": "low",
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_model"`) {
		t.Fatalf("101-rune CJK model name = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/models", map[string]any{
		"alias": "cjk-model-id-too-long", "name": "ok", "provider": "acme", "modelId": cjk(201),
		"efforts": []string{"low"}, "defaultEffort": "low",
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_model"`) {
		t.Fatalf("201-rune CJK modelId = %d %s", status, raw)
	}

	// Profile name 100/101 and intendedUse 500/501 CJK runes.
	status, raw = env.authedReq(token, "POST", "/v1/profiles", map[string]any{
		"slug": "cjk-profile", "name": cjk(100), "intendedUse": cjk(500),
		"modelAlias": "m1", "effort": "low",
	})
	if status != 201 {
		t.Fatalf("100-rune CJK profile name and 500-rune CJK intendedUse = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/profiles", map[string]any{
		"slug": "cjk-profile-name-too-long", "name": cjk(101), "intendedUse": "ok",
		"modelAlias": "m1", "effort": "low",
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) {
		t.Fatalf("101-rune CJK profile name = %d %s", status, raw)
	}
	status, raw = env.authedReq(token, "POST", "/v1/profiles", map[string]any{
		"slug": "cjk-profile-use-too-long", "name": "ok", "intendedUse": cjk(501),
		"modelAlias": "m1", "effort": "low",
	})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) {
		t.Fatalf("501-rune CJK intendedUse = %d %s", status, raw)
	}

	// Pairing deviceName: 101 CJK runes rejected without consuming the code,
	// then 100 CJK runes accepted and echoes the CJK nodeName.
	pairing, err := env.node.CreatePairingCode()
	if err != nil {
		t.Fatal(err)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": pairing.Code, "deviceName": cjk(101)})
	if status != 400 || !strings.Contains(string(raw), `"code":"invalid_request"`) {
		t.Fatalf("101-rune CJK deviceName = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": pairing.Code, "deviceName": cjk(100)})
	if status != 200 {
		t.Fatalf("100-rune CJK deviceName = %d %s", status, raw)
	}
	var pairResp struct {
		DeviceToken string `json:"deviceToken"`
		NodeName    string `json:"nodeName"`
	}
	if err := json.Unmarshal(raw, &pairResp); err != nil || pairResp.DeviceToken == "" || pairResp.NodeName != cjk(100) {
		t.Fatalf("CJK pairing response = %s err=%v", raw, err)
	}

	// Worker and mutation requestId: 200 CJK runes accepted, 201 rejected.
	status, raw = env.do("POST", "/v1/workers", map[string]any{
		"requestId": cjk(200), "projectId": "demo", "profileId": "task", "brief": "cjk request id",
	}, withBearer(pairResp.DeviceToken))
	if status != 201 {
		t.Fatalf("200-rune CJK worker requestId = %d %s", status, raw)
	}
	var worker model.Worker
	if err := json.Unmarshal(raw, &worker); err != nil || worker.ID == "" {
		t.Fatalf("decode CJK worker = %s err=%v", raw, err)
	}
	status, raw = env.do("POST", "/v1/workers", map[string]any{
		"requestId": cjk(201), "projectId": "demo", "profileId": "task", "brief": "cjk request id too long",
	}, withBearer(pairResp.DeviceToken))
	if status != 400 || !strings.Contains(string(raw), "requestId is required (max 200 characters)") {
		t.Fatalf("201-rune CJK worker requestId = %d %s", status, raw)
	}
	if id, ok := env.node.validateMutationRequestID(cjk(200)); !ok || id != cjk(200) {
		t.Fatalf("200-rune CJK mutation requestId rejected")
	}
	if _, ok := env.node.validateMutationRequestID(cjk(201)); ok {
		t.Fatal("201-rune CJK mutation requestId accepted")
	}
}
