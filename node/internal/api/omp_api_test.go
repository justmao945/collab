package api

import (
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/idgen"
	"collab/node/internal/model"
)

func TestOmpProviderUnavailableCreate(t *testing.T) {
	missing := filepath.Join(t.TempDir(), "missing-omp")
	env := newAPIEnvWithOmp(t, nil, &config.OmpConfig{Path: missing})
	status, raw := env.do(http.MethodGet, "/v1/providers", nil, env.token)
	if status != 200 {
		t.Fatalf("providers status=%d body=%s", status, raw)
	}
	providers := decodeBody[struct {
		Providers []map[string]any `json:"providers"`
	}](t, raw)
	ompFound := false
	for _, p := range providers.Providers {
		if p["id"] == "omp" {
			ompFound = true
			if p["name"] != "omp" || p["configured"] != false {
				t.Fatalf("missing omp provider = %v", p)
			}
		}
	}
	if !ompFound {
		t.Fatalf("providers missing omp: %v", providers.Providers)
	}
	status, raw = env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "omp-missing-bin", "projectId": "demo", "profileId": "omp", "brief": "hello",
	}, env.token)
	if status != 409 || !strings.Contains(string(raw), "provider_not_configured") {
		t.Fatalf("unavailable omp create = %d %s", status, raw)
	}
	status, raw = env.do(http.MethodGet, "/v1/workers", nil, env.token)
	if status != 200 {
		t.Fatalf("workers list status=%d body=%s", status, raw)
	}
	list := decodeBody[struct {
		Workers []map[string]any `json:"workers"`
	}](t, raw)
	if len(list.Workers) != 0 {
		t.Fatalf("precheck failure created worker: %v", list.Workers)
	}
}

func writeDummyOmp(t *testing.T) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "fake-omp-bin")
	if err := os.WriteFile(path, []byte("#!/bin/sh\nexit 0\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestOmpCreateRecordSkipsKeyPrecheck(t *testing.T) {
	t.Run("configured model and thinking", func(t *testing.T) {
		ompPath := writeDummyOmp(t)
		env := newAPIEnvWithOmp(t, map[string]string{}, &config.OmpConfig{
			Path: ompPath, Model: "kimi-k3", Thinking: "high",
		})
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "omp-create-1", "projectId": "demo", "profileId": "omp", "brief": "omp brief",
		}, env.token)
		if status != 201 {
			t.Fatalf("omp create = %d %s", status, raw)
		}
		summary := assertSummaryBoundary(t, raw)
		if summary["profileId"] != "omp" || summary["profileName"] != "omp Worker" ||
			summary["profileRevision"] != float64(1) || summary["modelAlias"] != "omp" ||
			summary["modelName"] != "kimi-k3" || summary["effort"] != "high" ||
			summary["status"] != "queued" {
			t.Fatalf("omp summary = %v", summary)
		}
		id := summary["id"].(string)
		rec, err := env.st.GetWorker(id)
		if err != nil {
			t.Fatal(err)
		}
		if rec.Executor != "omp" || rec.Provider != "omp" || rec.ModelID != "kimi-k3" ||
			rec.ContextWindow != 0 || rec.ModelAlias != "omp" || rec.ModelName != "kimi-k3" || rec.Effort != "high" {
			t.Fatalf("omp record = %+v", rec)
		}
		if rec.SessionID != strings.ToLower(rec.SessionID) || len(rec.SessionID) != 36 {
			t.Fatalf("omp session id = %q", rec.SessionID)
		}
	})
	t.Run("defaults", func(t *testing.T) {
		ompPath := writeDummyOmp(t)
		env := newAPIEnvWithOmp(t, map[string]string{}, &config.OmpConfig{Path: ompPath})
		status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
			"requestId": "omp-create-2", "projectId": "demo", "profileId": "omp", "brief": "omp default brief",
		}, env.token)
		if status != 201 {
			t.Fatalf("omp default create = %d %s", status, raw)
		}
		summary := assertSummaryBoundary(t, raw)
		if summary["modelAlias"] != "omp" || summary["modelName"] != "omp default" || summary["effort"] != "" {
			t.Fatalf("omp default summary = %v", summary)
		}
		rec, err := env.st.GetWorker(summary["id"].(string))
		if err != nil {
			t.Fatal(err)
		}
		if rec.Executor != "omp" || rec.Provider != "omp" || rec.ModelID != "" || rec.ContextWindow != 0 {
			t.Fatalf("omp default record = %+v", rec)
		}
	})
}

func TestOmpConcurrencyCap(t *testing.T) {
	env := newAPIEnvWithOmp(t, map[string]string{}, &config.OmpConfig{Path: writeDummyOmp(t)})
	project, err := env.st.GetProject("demo")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	for i := range config.MaxConcurrentOmpWorkers {
		rec := model.WorkerRecord{
			Worker: model.Worker{
				ID: fmt.Sprintf("seed-omp-%d", i), ProjectID: project.ID, ProfileID: "omp", ProfileRevision: 1,
				Name: "seed omp", ModelAlias: "omp", ModelName: "omp default", Brief: "seed brief",
				Status: "queued", CreatedAt: now, UpdatedAt: now,
				ChangedPaths: []string{}, TestEvidence: []string{},
			},
			ProjectName: project.Name(), ProjectRoot: project.Root, ProfileName: "omp Worker",
			ProfilePrompt: "omp prompt", SessionID: idgen.UUID(),
			Executor: "omp", Provider: "omp",
		}
		if err := env.st.CreateWorker(&rec); err != nil {
			t.Fatalf("seed omp %d: %v", i, err)
		}
	}
	status, raw := env.do(http.MethodPost, "/v1/workers", map[string]any{
		"requestId": "omp-cap-over", "projectId": "demo", "profileId": "omp", "brief": "one too many",
	}, env.token)
	if status != 409 || !strings.Contains(string(raw), "worker_limit_reached") {
		t.Fatalf("omp cap create = %d %s", status, raw)
	}
	if !strings.Contains(string(raw), "omp") {
		t.Fatalf("omp cap error did not identify omp limit: %s", raw)
	}
	count, err := env.st.CountActiveOmpWorkers()
	if err != nil || count != config.MaxConcurrentOmpWorkers {
		t.Fatalf("active omp count = %d err=%v", count, err)
	}
}
