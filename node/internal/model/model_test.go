package model

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestUsageSnapshotAndSummaryMixedReportedRounds(t *testing.T) {
	var state WorkerUsageState
	rec := WorkerRecord{
		Worker:     Worker{ID: "w-usage", Title: "Usage task", Status: "idle", ContextWindow: 1000},
		UsageState: state,
	}
	summary := rec.Summary(time.Now())
	if summary.Usage.ContextWindow == nil || *summary.Usage.ContextWindow != 1000 {
		t.Fatalf("context window = %v", summary.Usage.ContextWindow)
	}
	if summary.Usage.ContextTokens != nil || summary.Usage.InputTokens != nil ||
		summary.Usage.OutputTokens != nil || summary.Usage.CachedInputTokens != nil ||
		summary.Usage.OutputTokensPerSecond != nil {
		t.Fatalf("zero usage = %+v, want nil token/rate pointers", summary.Usage)
	}
	if summary.Usage.Requests == nil || *summary.Usage.Requests != 0 {
		t.Fatalf("zero usage requests = %v, want 0", summary.Usage.Requests)
	}

	// Two successful rounds without usage blocks still count as requests,
	// while all token/cache/context values remain explicitly unavailable.
	if state.RecordRound(999, 99, 9, false, 900) || state.RecordRound(888, 88, 8, false, 800) {
		t.Fatal("unreported round returned reported=true")
	}
	if state.UsageRounds != 2 || state.ReportedRounds != 0 || state.Input != 0 || state.Output != 0 || state.Cache != 0 {
		t.Fatalf("unreported state = %+v", state)
	}
	snap := state.Snapshot()
	if snap.Requests == nil || *snap.Requests != 2 {
		t.Fatalf("requests snapshot = %v", snap.Requests)
	}
	if snap.Input != nil || snap.Output != nil || snap.Cache != nil ||
		snap.CacheRate != nil || snap.Context != nil || snap.OutputRate != nil {
		t.Fatalf("unreported snapshot = %+v, want nil token pointers", snap)
	}
	rec.UsageState = state
	summary = rec.Summary(time.Now())
	if summary.Usage.Requests == nil || *summary.Usage.Requests != 2 {
		t.Fatalf("summary requests = %v", summary.Usage.Requests)
	}
	if summary.Usage.ContextTokens != nil || summary.Usage.InputTokens != nil ||
		summary.Usage.OutputTokens != nil || summary.Usage.CachedInputTokens != nil ||
		summary.Usage.OutputTokensPerSecond != nil {
		t.Fatalf("unreported summary = %+v, want nil token pointers", summary.Usage)
	}
	raw, err := json.Marshal(summary)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		`"requests":2`, `"inputTokens":null`, `"outputTokens":null`,
		`"cachedInputTokens":null`, `"contextTokens":null`, `"outputTokensPerSecond":null`,
	} {
		if !strings.Contains(string(raw), want) {
			t.Fatalf("summary JSON %s missing %s", raw, want)
		}
	}

	// A later reported round contributes real totals; another unreported round
	// still counts in requests and cannot alter token/context/rate values.
	if !state.RecordRound(100, 10, 20, true, 500) {
		t.Fatal("reported round returned reported=false")
	}
	if state.UsageRounds != 3 || state.ReportedRounds != 1 ||
		state.Input != 100 || state.Output != 10 || state.Cache != 20 ||
		state.Context != 100 || state.MeasuredTokens != 10 || state.GenerationMs != 500 {
		t.Fatalf("mixed state = %+v", state)
	}
	snap = state.Snapshot()
	if snap.Requests == nil || *snap.Requests != 3 ||
		snap.Input == nil || *snap.Input != 100 ||
		snap.Output == nil || *snap.Output != 10 ||
		snap.Cache == nil || *snap.Cache != 20 ||
		snap.Context == nil || *snap.Context != 100 ||
		snap.CacheRate == nil || *snap.CacheRate != 20 ||
		snap.OutputRate == nil || *snap.OutputRate != 20 {
		t.Fatalf("mixed snapshot = %+v", snap)
	}
	rec.UsageState = state
	summary = rec.Summary(time.Now())
	if summary.Usage.Requests == nil || *summary.Usage.Requests != 3 ||
		summary.Usage.InputTokens == nil || *summary.Usage.InputTokens != 100 ||
		summary.Usage.OutputTokens == nil || *summary.Usage.OutputTokens != 10 ||
		summary.Usage.CachedInputTokens == nil || *summary.Usage.CachedInputTokens != 20 ||
		summary.Usage.ContextTokens == nil || *summary.Usage.ContextTokens != 100 ||
		summary.Usage.OutputTokensPerSecond == nil || *summary.Usage.OutputTokensPerSecond != 20 {
		t.Fatalf("mixed summary = %+v", summary.Usage)
	}
}
