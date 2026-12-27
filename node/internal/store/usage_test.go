package store

import (
	"testing"
	"time"

	"collab/node/internal/model"
)

func TestCommitAssistantRoundUsageMixedRoundsPersistAcrossRestart(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	rec := env.createWorker("w-usage-mixed", "queued", "usage")
	if ok, err := env.st.StartWorker(&rec, initialMessages("usage")); err != nil || !ok {
		t.Fatalf("StartWorker ok=%v err=%v", ok, err)
	}
	got, _, err := env.st.CommitAssistantRound("w-usage-mixed",
		model.ContextMessage{Role: "assistant", Content: "first"}, 100, 10, 20, true, 500)
	if err != nil {
		t.Fatal(err)
	}
	if got.UsageState.UsageRounds != 1 || got.UsageState.ReportedRounds != 1 ||
		got.UsageState.Input != 100 || got.UsageState.Output != 10 || got.UsageState.Cache != 20 {
		t.Fatalf("reported round state = %+v", got.UsageState)
	}
	if _, err := env.st.BeginNextRound("w-usage-mixed"); err != nil {
		t.Fatal(err)
	}
	got, _, err = env.st.CommitAssistantRound("w-usage-mixed",
		model.ContextMessage{Role: "assistant", Content: "second"}, 999, 99, 9, false, 900)
	if err != nil {
		t.Fatal(err)
	}
	if got.UsageState.UsageRounds != 2 || got.UsageState.ReportedRounds != 1 ||
		got.UsageState.Input != 100 || got.UsageState.Output != 10 || got.UsageState.Cache != 20 ||
		got.UsageState.Context != 100 || got.UsageState.MeasuredTokens != 10 || got.UsageState.GenerationMs != 500 {
		t.Fatalf("mixed round state = %+v", got.UsageState)
	}
	if got.Usage.Requests == nil || *got.Usage.Requests != 2 ||
		got.Usage.Input == nil || *got.Usage.Input != 100 ||
		got.Usage.Output == nil || *got.Usage.Output != 10 ||
		got.Usage.Cache == nil || *got.Usage.Cache != 20 ||
		got.Usage.Context == nil || *got.Usage.Context != 100 ||
		got.Usage.OutputRate == nil || *got.Usage.OutputRate != 20 {
		t.Fatalf("snapshot usage = %+v", got.Usage)
	}

	restarted := env.reopen()
	stored, err := restarted.GetWorker("w-usage-mixed")
	if err != nil {
		t.Fatal(err)
	}
	if stored.UsageState.UsageRounds != 2 || stored.UsageState.ReportedRounds != 1 ||
		stored.UsageState.Input != 100 || stored.UsageState.Output != 10 || stored.UsageState.Cache != 20 {
		t.Fatalf("restarted usage state = %+v", stored.UsageState)
	}
	summary := stored.Summary(time.Now())
	if summary.Usage.Requests == nil || *summary.Usage.Requests != 2 ||
		summary.Usage.InputTokens == nil || *summary.Usage.InputTokens != 100 ||
		summary.Usage.OutputTokens == nil || *summary.Usage.OutputTokens != 10 ||
		summary.Usage.CachedInputTokens == nil || *summary.Usage.CachedInputTokens != 20 ||
		summary.Usage.ContextTokens == nil || *summary.Usage.ContextTokens != 100 ||
		summary.Usage.OutputTokensPerSecond == nil || *summary.Usage.OutputTokensPerSecond != 20 {
		t.Fatalf("restarted summary usage = %+v", summary.Usage)
	}
	_ = restarted.Close()
}
