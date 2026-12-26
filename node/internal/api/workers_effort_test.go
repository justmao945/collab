package api

import (
	"encoding/json"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/model"
)

func TestResolveWorkerEffortPrecedence(t *testing.T) {
	ptr := func(v string) *string { return &v }
	modelWithDefault := config.ModelConfig{
		Alias: "m1", Name: "Model One", Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
		Efforts: []string{"low", "high", "max"}, DefaultEffort: "max",
	}
	modelWithoutDefault := modelWithDefault
	modelWithoutDefault.DefaultEffort = ""
	modelWithoutEfforts := modelWithDefault
	modelWithoutEfforts.Efforts = []string{}
	modelInvalidDefault := modelWithDefault
	modelInvalidDefault.DefaultEffort = "turbo"

	tests := []struct {
		name      string
		requested *string
		profile   string
		model     config.ModelConfig
		want      string
		wantOK    bool
	}{
		{name: "explicit request overrides profile and catalog", requested: ptr("low"), profile: "high", model: modelWithDefault, want: "low", wantOK: true},
		{name: "profile overrides catalog default", profile: "high", model: modelWithDefault, want: "high", wantOK: true},
		{name: "blank request falls back to profile", requested: ptr("   "), profile: "low", model: modelWithDefault, want: "low", wantOK: true},
		{name: "catalog default selected when request and profile blank", model: modelWithDefault, want: "max", wantOK: true},
		{name: "all blanks leave provider default allowed", model: modelWithoutDefault, want: "", wantOK: true},
		{name: "unsupported explicit request rejected", requested: ptr("turbo"), profile: "high", model: modelWithDefault, wantOK: false},
		{name: "unsupported profile effort rejected", profile: "turbo", model: modelWithDefault, wantOK: false},
		{name: "unsupported catalog default rejected", model: modelInvalidDefault, wantOK: false},
		{name: "catalog default without efforts rejected", model: modelWithoutEfforts, wantOK: false},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := resolveWorkerEffort(tc.requested, tc.profile, tc.model)
			if got != tc.want || ok != tc.wantOK {
				t.Fatalf("resolveWorkerEffort() = %q, %v; want %q, %v", got, ok, tc.want, tc.wantOK)
			}
		})
	}
}

func TestWorkerEffortUsesModelCatalogDefaultAndPrecedence(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("effort-phone")
	ptr := func(v string) *string { return &v }

	status, raw := env.do("POST", "/v1/projects", map[string]any{
		"id": "effort-project", "name": "Effort Project", "root": env.project, "maxWorkers": 8,
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create effort project = %d %s", status, raw)
	}

	// Clear the built-in task Profile effort: the built-in model catalog default
	// max must be selected, validated, and snapshotted for the new Worker.
	status, raw = env.do("GET", "/v1/profiles", nil, withBearer(token))
	if status != 200 {
		t.Fatalf("list profiles = %d %s", status, raw)
	}
	var profileList struct {
		Profiles []model.Profile `json:"profiles"`
	}
	if err := json.Unmarshal(raw, &profileList); err != nil {
		t.Fatal(err)
	}
	var taskProfile model.Profile
	for _, p := range profileList.Profiles {
		if p.ID == "task" {
			taskProfile = p
		}
	}
	if taskProfile.ID != "task" {
		t.Fatalf("built-in task profile missing: %+v", profileList.Profiles)
	}
	status, raw = env.do("PUT", "/v1/profiles/task", map[string]any{
		"slug": taskProfile.Slug, "name": taskProfile.Name, "intendedUse": taskProfile.IntendedUse,
		"modelAlias": taskProfile.ModelAlias, "effort": "", "revision": taskProfile.Revision,
	}, withBearer(token))
	if status != 200 {
		t.Fatalf("blank task profile effort = %d %s", status, raw)
	}
	var blankTask model.Profile
	if err := json.Unmarshal(raw, &blankTask); err != nil || blankTask.Effort != "" {
		t.Fatalf("profile effort blank semantics = %+v err=%v", blankTask, err)
	}

	createWorker := func(requestID, profileID string, effort *string) model.Worker {
		t.Helper()
		body := map[string]any{
			"requestId": requestID, "projectId": "effort-project", "profileId": profileID, "brief": "effort check",
		}
		if effort != nil {
			body["effort"] = *effort
		}
		status, raw := env.do("POST", "/v1/workers", body, withBearer(token))
		if status != 201 {
			t.Fatalf("create worker %s = %d %s", requestID, status, raw)
		}
		var worker model.Worker
		if err := json.Unmarshal(raw, &worker); err != nil {
			t.Fatalf("decode worker %s: %v", requestID, err)
		}
		return worker
	}

	builtinWorker := createWorker("effort-builtin-default", "task", nil)
	if builtinWorker.Effort != "max" || builtinWorker.ModelAlias != "deepseek-v4.1-flash" {
		t.Fatalf("built-in blank-profile worker = %+v, want catalog default max", builtinWorker)
	}
	status, raw = env.do("GET", "/v1/workers/"+builtinWorker.ID, nil, withBearer(token))
	if status != 200 {
		t.Fatalf("get built-in blank-profile worker = %d %s", status, raw)
	}
	var builtinSnapshot model.Worker
	if err := json.Unmarshal(raw, &builtinSnapshot); err != nil || builtinSnapshot.Effort != "max" {
		t.Fatalf("built-in worker snapshot effort = %+v err=%v", builtinSnapshot, err)
	}

	explicitLow := createWorker("effort-explicit-low", "task", ptr("low"))
	if explicitLow.Effort != "low" {
		t.Fatalf("explicit request worker effort = %q, want low", explicitLow.Effort)
	}

	// Custom model catalog default high overrides provider fallback only when
	// request and profile are blank.
	status, raw = env.do("POST", "/v1/models", map[string]any{
		"alias": "custom-default", "name": "Custom Default", "provider": "opencode-go",
		"modelId": "deepseek-v4.1-flash", "efforts": []string{"low", "high", "max"}, "defaultEffort": "high",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create custom-default model = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/profiles", map[string]any{
		"slug": "custom-default-profile", "name": "Custom Default Profile", "intendedUse": "effort test",
		"modelAlias": "custom-default", "effort": "",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create blank custom-default profile = %d %s", status, raw)
	}
	var customProfile model.Profile
	if err := json.Unmarshal(raw, &customProfile); err != nil || customProfile.Effort != "" {
		t.Fatalf("custom-profile = %+v err=%v", customProfile, err)
	}
	customWorker := createWorker("effort-custom-default", customProfile.ID, nil)
	if customWorker.Effort != "high" {
		t.Fatalf("custom model default worker effort = %q, want high", customWorker.Effort)
	}

	status, raw = env.do("POST", "/v1/profiles", map[string]any{
		"slug": "custom-profile-effort", "name": "Custom Profile Effort", "intendedUse": "effort test",
		"modelAlias": "custom-default", "effort": "low",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create effort-overriding profile = %d %s", status, raw)
	}
	var effortProfile model.Profile
	if err := json.Unmarshal(raw, &effortProfile); err != nil {
		t.Fatal(err)
	}
	profileWorker := createWorker("effort-profile-low", effortProfile.ID, nil)
	if profileWorker.Effort != "low" {
		t.Fatalf("profile effort override = %q, want low", profileWorker.Effort)
	}
	requestWorker := createWorker("effort-request-max", effortProfile.ID, ptr("max"))
	if requestWorker.Effort != "max" {
		t.Fatalf("explicit request effort override = %q, want max", requestWorker.Effort)
	}

	// Only when request, profile, and catalog are all blank may the provider
	// runtime apply its own default effort.
	status, raw = env.do("POST", "/v1/models", map[string]any{
		"alias": "provider-default", "name": "Provider Default", "provider": "opencode-go",
		"modelId": "deepseek-v4.1-flash", "efforts": []string{"low", "high", "max"}, "defaultEffort": "",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create provider-default model = %d %s", status, raw)
	}
	status, raw = env.do("POST", "/v1/profiles", map[string]any{
		"slug": "provider-default-profile", "name": "Provider Default Profile", "intendedUse": "effort test",
		"modelAlias": "provider-default", "effort": "",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("create provider-default profile = %d %s", status, raw)
	}
	var providerProfile model.Profile
	if err := json.Unmarshal(raw, &providerProfile); err != nil {
		t.Fatal(err)
	}
	providerWorker := createWorker("effort-provider-default", providerProfile.ID, nil)
	if providerWorker.Effort != "" {
		t.Fatalf("all-blank worker snapshot effort = %q, want empty provider-default marker", providerWorker.Effort)
	}
	waitFor(t, 5*time.Second, "all-blank provider default worker idle", func() bool {
		rec, err := env.st.GetWorker(providerWorker.ID)
		return err == nil && (rec.Status == "idle" || rec.Status == "failed")
	})
	rec, err := env.st.GetWorker(providerWorker.ID)
	if err != nil || rec.Status != "idle" || rec.Effort != "" {
		t.Fatalf("all-blank provider default worker = %+v err=%v", rec.Worker, err)
	}
}
