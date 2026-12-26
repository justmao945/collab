package api

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestNodeProjectModelSettingsCRUDAndValidation(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("config-phone")

	// Built-in model defaults are exposed in the device models API.
	status, raw := env.authedReq(token, "GET", "/v1/models", nil)
	if status != 200 {
		t.Fatalf("list models = %d %s", status, raw)
	}
	var modelList struct {
		Models []map[string]any `json:"models"`
	}
	if err := json.Unmarshal(raw, &modelList); err != nil {
		t.Fatal(err)
	}
	modelsByAlias := map[string]map[string]any{}
	for _, m := range modelList.Models {
		modelsByAlias[m["alias"].(string)] = m
	}
	ds := modelsByAlias["deepseek-v4.1-flash"]
	if ds == nil || ds["provider"] != "opencode-go" || ds["modelId"] != "deepseek-v4.1-flash" ||
		ds["name"] != "DeepSeek V4.1 Flash" {
		t.Fatalf("deepseek builtin model = %+v", ds)
	}
	if _, stale := ds["maxToolPolicy"]; stale {
		t.Fatalf("model still exposes maxToolPolicy: %+v", ds)
	}
	if efforts, _ := ds["efforts"].([]any); len(efforts) != 3 || efforts[0] != "low" || efforts[1] != "high" || efforts[2] != "max" {
		t.Fatalf("deepseek efforts = %+v", ds["efforts"])
	}
	if ds["defaultEffort"] != "max" {
		t.Fatalf("deepseek defaultEffort = %v", ds["defaultEffort"])
	}
	kimi := modelsByAlias["k3.1-pro"]
	if kimi == nil || kimi["provider"] != "kimi-code" || kimi["modelId"] != "k3.1-pro" ||
		kimi["name"] != "Kimi K3.1 Pro" || kimi["defaultEffort"] != "max" {
		t.Fatalf("kimi builtin model = %+v", kimi)
	}

	// Projects: create, validation, duplicate conflicts, edit, revision
	// conflict, delete, and delete-in-use protection.
	rootA := filepath.Join(t.TempDir(), "project-a")
	rootB := filepath.Join(t.TempDir(), "project-b")
	for _, dir := range []string{rootA, rootB} {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	createProject := map[string]any{
		"id": "proj-new", "name": "New Project", "root": rootA, "maxWorkers": 2,
	}
	status, raw = env.authedReq(token, "POST", "/v1/projects", createProject)
	if status != 201 {
		t.Fatalf("create project = %d %s", status, raw)
	}
	created := decodeJSON[struct {
		ID       string `json:"id"`
		Root     string `json:"root"`
		Revision int    `json:"revision"`
	}](t, raw)
	wantRoot, _ := filepath.EvalSymlinks(rootA)
	if created.ID != "proj-new" || created.Root != wantRoot || created.Revision != 1 {
		t.Fatalf("created project = %+v", created)
	}
	if strings.Contains(string(raw), "allowWrite") || strings.Contains(string(raw), "defaultProfileId") {
		t.Fatalf("project still exposes obsolete fields: %s", raw)
	}
	if status, raw := env.authedReq(token, "POST", "/v1/projects", createProject); status != 409 || !strings.Contains(string(raw), "project_exists") {
		t.Fatalf("duplicate project id = %d %s", status, raw)
	}
	dupName := map[string]any{
		"id": "proj-other", "name": "new project", "root": rootB, "maxWorkers": 1,
	}
	if status, raw := env.authedReq(token, "POST", "/v1/projects", dupName); status != 409 || !strings.Contains(string(raw), "project_name_conflict") {
		t.Fatalf("duplicate project name = %d %s", status, raw)
	}
	for _, bad := range []map[string]any{
		{"id": "bad1", "name": "Rel", "root": "relative/path"},
		{"id": "bad2", "name": "Missing", "root": filepath.Join(t.TempDir(), "missing")},
		{"id": "bad id", "name": "Bad ID", "root": rootB},
		{"id": "bad4", "name": "Too Many", "root": rootB, "maxWorkers": 99},
	} {
		if status, raw := env.authedReq(token, "POST", "/v1/projects", bad); status != 400 {
			t.Fatalf("invalid project %+v = %d %s", bad, status, raw)
		}
	}
	updateProject := map[string]any{
		"name": "New Project Edited", "root": rootB, "maxWorkers": 1, "revision": 1,
	}
	status, raw = env.authedReq(token, "PUT", "/v1/projects/proj-new", updateProject)
	if status != 200 {
		t.Fatalf("update project = %d %s", status, raw)
	}
	updated := decodeJSON[struct {
		Revision int    `json:"revision"`
		Root     string `json:"root"`
		Name     string `json:"name"`
	}](t, raw)
	wantRootB, _ := filepath.EvalSymlinks(rootB)
	if updated.Revision != 2 || updated.Root != wantRootB || updated.Name != "New Project Edited" {
		t.Fatalf("updated project = %+v", updated)
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/projects/proj-new", updateProject); status != 409 || !strings.Contains(string(raw), "revision_conflict") {
		t.Fatalf("stale project update = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "DELETE", "/v1/projects/proj-new?revision=1", nil); status != 409 || !strings.Contains(string(raw), "revision_conflict") {
		t.Fatalf("stale project delete = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "DELETE", "/v1/projects/proj-new?revision=2", nil); status != 200 || !strings.Contains(string(raw), `"deleted":true`) {
		t.Fatalf("delete unreferenced project = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "GET", "/v1/projects", nil); status != 200 || strings.Contains(string(raw), "proj-new") {
		t.Fatalf("deleted project still listed = %d %s", status, raw)
	}

	// Models: create, validation, duplicate, edit, revision conflict, delete,
	// and delete-in-use protection.
	createModel := map[string]any{
		"alias": "new-model", "name": "New Model", "provider": "acme", "modelId": "new-1",
		"efforts": []string{"low", "high"}, "defaultEffort": "low",
	}
	status, raw = env.authedReq(token, "POST", "/v1/models", createModel)
	if status != 201 {
		t.Fatalf("create model = %d %s", status, raw)
	}
	createdModel := decodeJSON[struct {
		Alias    string `json:"alias"`
		Revision int    `json:"revision"`
	}](t, raw)
	if createdModel.Alias != "new-model" || createdModel.Revision != 1 {
		t.Fatalf("created model = %+v", createdModel)
	}
	if status, raw := env.authedReq(token, "POST", "/v1/models", createModel); status != 409 || !strings.Contains(string(raw), "model_exists") {
		t.Fatalf("duplicate model = %d %s", status, raw)
	}
	for _, bad := range []map[string]any{
		{"alias": "badm", "name": "Bad", "provider": "acme", "modelId": "m1", "efforts": []string{"turbo"}},
		{"alias": "badm2", "name": "Bad", "provider": "acme", "modelId": "m1", "efforts": []string{"low"}, "defaultEffort": "high"},
		{"alias": "badm3", "name": "Bad", "provider": "acme", "modelId": "m1", "efforts": []string{"low", "low"}},
	} {
		if status, raw := env.authedReq(token, "POST", "/v1/models", bad); status != 400 {
			t.Fatalf("invalid model %+v = %d %s", bad, status, raw)
		}
	}
	updateModel := map[string]any{
		"name": "New Model Edited", "provider": "acme", "modelId": "new-1",
		"efforts": []string{"medium", "high"}, "defaultEffort": "medium", "revision": 1,
	}
	status, raw = env.authedReq(token, "PUT", "/v1/models/new-model", updateModel)
	if status != 200 || !strings.Contains(string(raw), `"revision":2`) || !strings.Contains(string(raw), `"name":"New Model Edited"`) {
		t.Fatalf("update model = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/models/new-model", updateModel); status != 409 || !strings.Contains(string(raw), "revision_conflict") {
		t.Fatalf("stale model update = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "DELETE", "/v1/models/new-model?revision=2", nil); status != 200 || !strings.Contains(string(raw), `"deleted":true`) {
		t.Fatalf("delete unreferenced model = %d %s", status, raw)
	}
	// Built-in model referenced by built-in task/designer profiles is protected.
	if status, raw := env.authedReq(token, "DELETE", "/v1/models/deepseek-v4.1-flash", nil); status != 409 || !strings.Contains(string(raw), "model_in_use") {
		t.Fatalf("delete in-use model = %d %s", status, raw)
	}

	// Settings: GET shape, PUT validation/revision, and QR origin update.
	status, raw = env.authedReq(token, "GET", "/v1/node", nil)
	if status != 200 {
		t.Fatalf("get settings = %d %s", status, raw)
	}
	if strings.Contains(string(raw), `"tls"`) || strings.Contains(string(raw), "spki") ||
		strings.Contains(string(raw), "tokenConfigured") || strings.Contains(string(raw), "configToken") {
		t.Fatalf("settings leaked stale TLS/token fields: %s", raw)
	}
	if strings.Contains(string(raw), "configListen") {
		t.Fatalf("node settings still exposes configListen: %s", raw)
	}
	var settingsResp struct {
		NodeName     string         `json:"nodeName"`
		PublicOrigin string         `json:"publicOrigin"`
		Listen       string         `json:"listen"`
		Revision     int            `json:"revision"`
		Limits       map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(raw, &settingsResp); err != nil {
		t.Fatal(err)
	}
	if settingsResp.Revision != 1 || settingsResp.PublicOrigin != env.settings.PublicOrigin ||
		settingsResp.Listen != env.runtime.DeviceListen || settingsResp.NodeName != "test node" {
		t.Fatalf("settings = %+v", settingsResp)
	}
	limits := map[string]any{}
	for k, v := range settingsResp.Limits {
		limits[k] = v
	}
	putSettings := map[string]any{
		"nodeName": "renamed node", "publicOrigin": "http://192.168.3.99:7443",
		"limits": limits, "revision": settingsResp.Revision,
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/node", putSettings); status != 200 {
		t.Fatalf("update settings = %d %s", status, raw)
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/node", putSettings); status != 409 || !strings.Contains(string(raw), "revision_conflict") {
		t.Fatalf("stale settings update = %d %s", status, raw)
	}
	badOrigin := map[string]any{
		"nodeName": "renamed node", "publicOrigin": "https://192.168.3.99:7443",
		"limits": limits, "revision": 2,
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/node", badOrigin); status != 400 {
		t.Fatalf("https publicOrigin accepted = %d %s", status, raw)
	}
	badOrigin["publicOrigin"] = "http://127.0.0.1:7443"
	if status, raw := env.authedReq(token, "PUT", "/v1/node", badOrigin); status != 400 {
		t.Fatalf("loopback publicOrigin accepted = %d %s", status, raw)
	}
	badLimits := map[string]any{}
	for k, v := range limits {
		badLimits[k] = v
	}
	badLimits["maxActiveWorkers"] = 1
	badSettings := map[string]any{
		"nodeName": "renamed node", "publicOrigin": "http://192.168.3.99:7443",
		"limits": badLimits, "revision": 2,
	}
	if status, raw := env.authedReq(token, "PUT", "/v1/node", badSettings); status != 400 {
		t.Fatalf("limits below project maxWorkers accepted = %d %s", status, raw)
	}

	status, raw = env.authedReq(token, "GET", "/v1/node", nil)
	if status != 200 {
		t.Fatalf("get updated settings = %d %s", status, raw)
	}
	var updatedSettings struct {
		NodeName     string `json:"nodeName"`
		PublicOrigin string `json:"publicOrigin"`
		Revision     int    `json:"revision"`
	}
	if err := json.Unmarshal(raw, &updatedSettings); err != nil {
		t.Fatal(err)
	}
	if updatedSettings.Revision != 2 || updatedSettings.NodeName != "renamed node" ||
		updatedSettings.PublicOrigin != "http://192.168.3.99:7443" {
		t.Fatalf("updated settings = %+v", updatedSettings)
	}
	pairing, err := env.node.CreatePairingCode()
	if err != nil {
		t.Fatalf("create pairing after settings update: %v", err)
	}
	var pairPayload qrPayload
	if err := json.Unmarshal([]byte(pairing.Payload), &pairPayload); err != nil {
		t.Fatalf("decode pairing payload: %v", err)
	}
	if pairPayload.V != 1 || pairPayload.Origin != "http://192.168.3.99:7443" ||
		pairPayload.Name != "renamed node" || pairPayload.Code != pairing.Code ||
		strings.Contains(pairing.Payload, "spki") || strings.Contains(pairing.Payload, "https://") {
		t.Fatalf("pairing after settings update = %s", pairing.Payload)
	}

	// Delete-in-use project: create a Worker in demo, then DEMO delete must fail.
	status, raw = env.do("POST", "/v1/pair", map[string]string{"code": pairing.Code, "deviceName": "phone"})
	if status != 200 || !strings.Contains(string(raw), `"nodeName":"renamed node"`) {
		t.Fatalf("pair after settings update = %d %s", status, raw)
	}
	var paired struct {
		DeviceToken string `json:"deviceToken"`
	}
	if err := json.Unmarshal(raw, &paired); err != nil || paired.DeviceToken == "" {
		t.Fatalf("pair response = %s, %v", raw, err)
	}
	deviceToken := paired.DeviceToken
	status, raw = env.do("POST", "/v1/workers", map[string]any{
		"requestId": "project-delete-in-use", "projectId": "demo", "profileId": "task",
		"brief": "Normal task in use",
	}, withBearer(deviceToken))
	if status != 201 {
		t.Fatalf("create worker for in-use project = %d %s", status, raw)
	}
	worker := decodeJSON[struct {
		ID string `json:"id"`
	}](t, raw)
	if status, raw := env.authedReq(token, "DELETE", "/v1/projects/demo", nil); status != 409 || !strings.Contains(string(raw), "project_in_use") {
		t.Fatalf("delete in-use project = %d %s", status, raw)
	}
	// Worker history is intact.
	if status, raw := env.authedReq(token, "GET", "/v1/workers/"+worker.ID, nil); status != 200 {
		t.Fatalf("worker history missing after project delete attempt = %d %s", status, raw)
	}
}

func TestBuiltinProfilesAndImmutableWorkerSnapshots(t *testing.T) {
	env := newTestEnv(t)
	deviceToken := env.pairDevice("phone")

	// Built-in Profiles are seeded once and exposed in device profiles API.
	status, raw := env.authedReq(deviceToken, "GET", "/v1/profiles", nil)
	if status != 200 {
		t.Fatalf("list profiles = %d %s", status, raw)
	}
	var profileList struct {
		Profiles []map[string]any `json:"profiles"`
	}
	if err := json.Unmarshal(raw, &profileList); err != nil {
		t.Fatal(err)
	}
	profilesByID := map[string]map[string]any{}
	for _, p := range profileList.Profiles {
		profilesByID[p["id"].(string)] = p
	}
	task := profilesByID["task"]
	if task == nil || task["slug"] != "task" || task["name"] != "General Worker" ||
		task["modelAlias"] != "deepseek-v4.1-flash" || task["effort"] != "max" ||
		task["revision"].(float64) != 1 {
		t.Fatalf("task builtin profile = %+v", task)
	}
	if _, stale := task["toolPolicy"]; stale {
		t.Fatalf("profile still exposes toolPolicy: %+v", task)
	}
	if _, stale := task["defaultProjectId"]; stale {
		t.Fatalf("profile still exposes defaultProjectId: %+v", task)
	}
	taskPrompt, _ := task["prompt"].(string)
	if !strings.Contains(strings.ToLower(taskPrompt), "no commit") && !strings.Contains(strings.ToLower(taskPrompt), "do not commit") {
		t.Fatalf("task prompt missing commit rule: %q", taskPrompt)
	}
	designer := profilesByID["designer"]
	if designer == nil || designer["slug"] != "designer" || designer["name"] != "Designer" ||
		designer["modelAlias"] != "k3.1-pro" || designer["effort"] != "max" ||
		designer["revision"].(float64) != 1 {
		t.Fatalf("designer builtin profile = %+v", designer)
	}
	designerPrompt, _ := designer["prompt"].(string)
	lowerDesigner := strings.ToLower(designerPrompt)
	for _, want := range []string{"48dp", "dark/light", "chinese/english", "empty", "loading", "error", "offline"} {
		if !strings.Contains(lowerDesigner, want) {
			t.Fatalf("designer prompt missing %q: %q", want, designerPrompt)
		}
	}
	if strings.Contains(lowerDesigner, "delegate") {
		t.Fatalf("designer prompt still restricts nested delegation: %q", designerPrompt)
	}

	createWorker := func(reqID, profileID, brief string) string {
		t.Helper()
		status, raw := env.do("POST", "/v1/workers", map[string]any{
			"requestId": reqID, "projectId": "demo", "profileId": profileID, "brief": brief,
		}, withBearer(deviceToken))
		if status != 201 {
			t.Fatalf("create worker profile=%s = %d %s", profileID, status, raw)
		}
		return decodeJSON[struct {
			ID string `json:"id"`
		}](t, raw).ID
	}
	workerID := createWorker("builtin-task-1", "task", "Normal task one")
	rec, err := env.st.GetWorker(workerID)
	if err != nil {
		t.Fatal(err)
	}
	if rec.ModelAlias != "deepseek-v4.1-flash" || rec.ModelName != "DeepSeek V4.1 Flash" ||
		rec.Effort != "max" || rec.Provider != "opencode-go" ||
		rec.ModelID != "deepseek-v4.1-flash" || rec.ProfilePrompt != taskPrompt || rec.ProfileRevision != 1 {
		t.Fatalf("task worker snapshot = %+v", rec)
	}
	designerWorkerID := createWorker("builtin-designer-1", "designer", "Normal design task")
	designerRec, err := env.st.GetWorker(designerWorkerID)
	if err != nil {
		t.Fatal(err)
	}
	if designerRec.ModelAlias != "k3.1-pro" || designerRec.ModelName != "Kimi K3.1 Pro" ||
		designerRec.Effort != "max" ||
		designerRec.Provider != "kimi-code" || designerRec.ModelID != "k3.1-pro" ||
		designerRec.ProfilePrompt != designerPrompt || designerRec.ProfileRevision != 1 {
		t.Fatalf("designer worker snapshot = %+v", designerRec)
	}

	waitFor(t, 8*time.Second, "initial builtin workers idle", func() bool {
		for _, id := range []string{workerID, designerWorkerID} {
			got, err := env.st.GetWorker(id)
			if err != nil || got.Status != "idle" {
				return false
			}
		}
		return true
	})

	// Editing the Profile (mobile Node Config omits prompt) preserves the stored prompt
	// and affects only subsequently created Workers.
	updatedTask := map[string]any{
		"slug": "task", "name": "General Worker", "intendedUse": task["intendedUse"],
		"modelAlias": "deepseek-v4.1-flash", "effort": "high", "revision": 1,
	}
	status, raw = env.authedReq(deviceToken, "PUT", "/v1/profiles/task", updatedTask)
	if status != 200 || !strings.Contains(string(raw), `"revision":2`) {
		t.Fatalf("update task profile = %d %s", status, raw)
	}
	var updatedTaskProfile struct {
		Prompt   string `json:"prompt"`
		Revision int    `json:"revision"`
	}
	if err := json.Unmarshal(raw, &updatedTaskProfile); err != nil || updatedTaskProfile.Prompt != taskPrompt || updatedTaskProfile.Revision != 2 {
		t.Fatalf("config profile edit did not preserve prompt: %+v err=%v body=%s", updatedTaskProfile, err, raw)
	}
	if got, err := env.st.GetWorker(workerID); err != nil || got.ProfilePrompt != taskPrompt || got.Effort != "max" || got.ProfileRevision != 1 {
		t.Fatalf("existing worker snapshot changed: %+v err=%v", got, err)
	}
	secondID := createWorker("builtin-task-2", "task", "Normal task two")
	second, err := env.st.GetWorker(secondID)
	if err != nil {
		t.Fatal(err)
	}
	if second.ProfilePrompt != taskPrompt || second.Effort != "high" || second.ProfileRevision != 2 {
		t.Fatalf("new worker did not use updated profile while preserving prompt: %+v", second)
	}
	// Wait for fake-provider workers to settle so cleanup is quick.
	waitFor(t, 8*time.Second, "updated task worker idle", func() bool {
		got, err := env.st.GetWorker(secondID)
		return err == nil && got.Status == "idle"
	})
}
