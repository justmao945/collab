package api

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	"collab/node/internal/model"
)

func TestWorkerAPIShapeCarriesRealUsageSpeedContextAndTiming(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("metrics-phone")
	profile := env.createProfile(token, map[string]any{
		"name": "Metrics", "slug": "metrics", "intendedUse": "measure",
		"prompt": "Measure carefully.", "modelAlias": "m1", "effort": "high",
	})
	profileID := profile["id"].(string)

	create := func(requestID, brief string) model.Worker {
		t.Helper()
		status, raw := env.do("POST", "/v1/workers", map[string]any{
			"requestId": requestID, "projectId": "demo", "profileId": profileID, "brief": brief,
		}, withBearer(token))
		if status != 201 {
			t.Fatalf("create worker %s = %d %s", requestID, status, raw)
		}
		return decodeJSON[model.Worker](t, raw)
	}
	getRaw := func(id string) map[string]any {
		t.Helper()
		status, raw := env.do("GET", "/v1/workers/"+id, nil, withBearer(token))
		if status != 200 {
			t.Fatalf("get worker %s = %d %s", id, status, raw)
		}
		decoded := map[string]any{}
		if err := json.Unmarshal(raw, &decoded); err != nil {
			t.Fatal(err)
		}
		return decoded
	}
	waitIdle := func(id string) model.Worker {
		t.Helper()
		var last model.Worker
		waitFor(t, 8*time.Second, "worker "+id+" idle", func() bool {
			status, raw := env.do("GET", "/v1/workers/"+id, nil, withBearer(token))
			if status != 200 {
				t.Fatalf("get worker %s = %d %s", id, status, raw)
			}
			last = decodeJSON[model.Worker](t, raw)
			return last.Status == "idle"
		})
		return last
	}

	reported := create("metrics-reported", "normal metrics task")
	done := waitIdle(reported.ID)
	if done.ContextWindow != 1_000_000 {
		t.Fatalf("contextWindow = %d, want 1000000 for opencode-go/deepseek-v4.1-flash", done.ContextWindow)
	}
	if done.StartedAt == "" || done.FinishedAt == "" {
		t.Fatalf("startedAt=%q finishedAt=%q, want run timestamps", done.StartedAt, done.FinishedAt)
	}
	if done.Usage.Requests != 1 || done.Usage.Input != 100 || done.Usage.Output != 10 ||
		done.Usage.Cache != 20 || done.Usage.CacheRate != 20 {
		t.Fatalf("usage = %+v", done.Usage)
	}
	if done.Usage.Context == nil || *done.Usage.Context != 100 {
		t.Fatalf("usage.context = %v, want 100", done.Usage.Context)
	}
	if done.Usage.OutputRate == nil || *done.Usage.OutputRate != 20 {
		t.Fatalf("usage.outputRate = %v, want 20 (10 tokens / 0.5s)", done.Usage.OutputRate)
	}
	body := getRaw(done.ID)
	if body["contextWindow"] != float64(1_000_000) {
		t.Fatalf("raw contextWindow = %v", body["contextWindow"])
	}
	rawUsage, ok := body["usage"].(map[string]any)
	if !ok || rawUsage["requests"] != float64(1) {
		t.Fatalf("raw usage = %v", body["usage"])
	}

	noUsage := create("metrics-no-usage", "NO_USAGE omitted metrics")
	doneNoUsage := waitIdle(noUsage.ID)
	if doneNoUsage.Usage.Requests != 0 || doneNoUsage.Usage.Input != 0 ||
		doneNoUsage.Usage.Context != nil || doneNoUsage.Usage.OutputRate != nil {
		t.Fatalf("omitted usage should stay unavailable: %+v", doneNoUsage.Usage)
	}
	rawNoUsage := getRaw(doneNoUsage.ID)
	usageObj := rawNoUsage["usage"].(map[string]any)
	for _, key := range []string{"context", "outputRate"} {
		if _, exists := usageObj[key]; exists {
			t.Fatalf("omitted provider usage exposed fabricated %q: %v", key, usageObj)
		}
	}
	if doneNoUsage.StartedAt == "" || doneNoUsage.FinishedAt == "" || doneNoUsage.ContextWindow != 1_000_000 {
		t.Fatalf("non-usage real fields missing: %+v", doneNoUsage)
	}

	noTiming := create("metrics-no-timing", "NO_TIMING no measurable rate")
	doneNoTiming := waitIdle(noTiming.ID)
	if doneNoTiming.Usage.Requests != 1 || doneNoTiming.Usage.Context == nil ||
		*doneNoTiming.Usage.Context != 100 || doneNoTiming.Usage.OutputRate != nil {
		t.Fatalf("usage without timing = %+v", doneNoTiming.Usage)
	}
	rawNoTiming := getRaw(doneNoTiming.ID)
	if strings.Contains(string(mustJSON(t, rawNoTiming)), `"outputRate"`) {
		t.Fatalf("unmeasurable rate was exposed: %v", rawNoTiming)
	}
}

func mustJSON(t *testing.T, value any) []byte {
	t.Helper()
	raw, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}
