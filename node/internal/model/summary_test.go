package model

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestSummaryTierExecutorAndPhase(t *testing.T) {
	cases := []struct {
		name     string
		rec      WorkerRecord
		tier     string
		executor string
		phase    string
	}{
		{"frozen tier and executor", WorkerRecord{Worker: Worker{Status: "idle"}, Tier: "slow", Executor: "omp"}, "slow", "omp", ""},
		{"legacy small fallback", WorkerRecord{Worker: Worker{ProfileID: "small", Status: "idle"}}, "small", "", ""},
		{"legacy omp-good fallback", WorkerRecord{Worker: Worker{ProfileID: "omp-good", Status: "queued"}}, "good", "", "waiting"},
		{"legacy unknown fallback good", WorkerRecord{Worker: Worker{ProfileID: "designer", Status: "running", CurrentActivity: "Thinking"}}, "good", "", "thinking"},
		{"queued waiting", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "queued", CurrentActivity: "Waiting"}}, "good", "", "waiting"},
		{"running thinking empty activity", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "running"}}, "good", "", "thinking"},
		{"running resuming", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "running", CurrentActivity: "Resuming"}}, "good", "", "thinking"},
		{"running responding", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "running", CurrentActivity: "Responding"}}, "good", "", "thinking"},
		{"running working", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "running", CurrentActivity: "Running bash"}}, "good", "", "working"},
		{"running waiting", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "running", CurrentActivity: "Waiting"}}, "good", "", "waiting"},
		{"terminal omits phase", WorkerRecord{Worker: Worker{ProfileID: "good", Status: "idle", CurrentActivity: "Running bash"}}, "good", "", ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			summary := tc.rec.Summary(time.Now())
			if summary.Tier != tc.tier || summary.Executor != tc.executor || summary.Phase != tc.phase {
				t.Fatalf("summary tier=%q executor=%q phase=%q, want %q/%q/%q",
					summary.Tier, summary.Executor, summary.Phase, tc.tier, tc.executor, tc.phase)
			}
			raw, err := json.Marshal(summary)
			if err != nil {
				t.Fatal(err)
			}
			if tc.phase == "" && strings.Contains(string(raw), `"phase"`) {
				t.Fatalf("terminal summary included phase: %s", raw)
			}
			if tc.phase != "" && !strings.Contains(string(raw), `"phase":"`+tc.phase+`"`) {
				t.Fatalf("active summary missing phase %q: %s", tc.phase, raw)
			}
			if !strings.Contains(string(raw), `"tier":"`+tc.tier+`"`) ||
				!strings.Contains(string(raw), `"executor":`) {
				t.Fatalf("summary missing tier/executor: %s", raw)
			}
		})
	}
}
