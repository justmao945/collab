package agent

import (
	"fmt"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/redact"
)

const (
	// maxModelRounds caps normal provider rounds before the loop forces one
	// final-report round and then falls back to a synthesized report.
	maxModelRounds = 200

	finalReportMarker = "[node final-report-required] Reply with the final report now. Do not call tools."

	maxFallbackBytes        = 4 << 10
	maxFallbackChangedPaths = 20
	maxFallbackToolNames    = 8
)

// hasFinalReportRequest reports whether the context already contains the
// internal final-report marker, so empty/reasoning-only recovery never loops.
func hasFinalReportRequest(mc *modelContext) bool {
	for _, m := range mc.Messages {
		if m.Role == "user" && strings.TrimSpace(m.Content) == finalReportMarker {
			return true
		}
	}
	return false
}

// emptyAssistantFinal reports whether a no-tool-call assistant message would
// be an empty/whitespace/reasoning-only final response.
func emptyAssistantFinal(m provider.Message) bool {
	return len(m.ToolCalls) == 0 && strings.TrimSpace(m.Content) == ""
}

func (a *workerRuntime) atRoundLimit() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.rec.Turn >= maxModelRounds
}

// forceFinalReport starts one more non-final round with the internal marker
// appended last in durable context.
func (a *workerRuntime) forceFinalReport(mc *modelContext, wc *model.WorkerContext) error {
	if _, err := a.boundary(mc, wc, false, ""); err != nil {
		return err
	}
	mc.addUser(finalReportMarker)
	return a.persistContext(mc)
}

// finalizeFallback finalizes an idle Worker with a deterministic bounded
// report built only from internal stats when the model produced no usable
// final assistant message.
func (a *workerRuntime) finalizeFallback() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.finalized || a.aborting || a.shuttingDown || a.rec.Status != "running" {
		return errStopped
	}
	if a.testCrash("before_finalize") {
		return errSimulatedCrash
	}
	a.rec.Status = "idle"
	a.rec.Result = strings.TrimRight(truncateResult(fallbackReport(a.rec)), "\n")
	a.rec.CurrentActivity = ""
	a.rec.FinishedAt = time.Now().UTC().Format(time.RFC3339Nano)
	a.rec.Error = ""
	if err := a.sup.st.UpdateWorker(&a.rec); err != nil {
		return err
	}
	a.finalized = true
	a.closeDone()
	a.log("info", "worker idle")
	return nil
}

// fallbackReport builds the bounded deterministic report. It includes only
// internal stats, bounded relative paths, redacted errors, and tool counts —
// never brief, prompts, reasoning, tool output, secrets, or absolute paths.
func fallbackReport(rec model.WorkerRecord) string {
	counts, current := model.SummarizeTodos(rec.Todos)
	total := len(rec.Todos)
	if total == 0 {
		total = counts.Pending + counts.InProgress + counts.Completed
	}
	current = strings.TrimSpace(current)
	if current == "" {
		current = "none"
	} else {
		current = redact.Message(current, 120)
	}
	paths := fallbackPaths(rec.ChangedPaths)
	tools := fallbackTools(rec.ToolStats)
	blockers := "none"
	if strings.TrimSpace(rec.Error) != "" {
		blockers = redact.Message(rec.Error, 500)
		if blockers == "" {
			blockers = "none"
		}
	}
	status := rec.Status
	if status == "" {
		status = "idle"
	}
	var b strings.Builder
	b.WriteString("[final report unavailable: model ended without a final assistant message]\n")
	fmt.Fprintf(&b, "Status: %s (turn %d)\n", redact.Message(status, 32), rec.Turn)
	fmt.Fprintf(&b, "Summary: %d/%d todos complete; current: %s\n", counts.Completed, total, current)
	fmt.Fprintf(&b, "Changed paths: %s\n", paths)
	fmt.Fprintf(&b, "Verification: %d evidence item(s)\n", len(rec.TestEvidence))
	fmt.Fprintf(&b, "Tools: %s\n", tools)
	fmt.Fprintf(&b, "Blockers: %s", blockers)
	out := b.String()
	if len(out) > maxFallbackBytes {
		out = truncateUTF8String(out, maxFallbackBytes)
	}
	return out
}

func fallbackPaths(paths []string) string {
	seen := map[string]bool{}
	out := make([]string, 0, maxFallbackChangedPaths)
	for _, raw := range paths {
		p := strings.TrimSpace(raw)
		if p == "" || filepath.IsAbs(p) || strings.HasPrefix(p, "/") || strings.HasPrefix(p, "\\") {
			continue
		}
		if strings.ContainsAny(p, "\r\n\x00") {
			continue
		}
		p = redact.String(p)
		if p == "" || filepath.IsAbs(p) || strings.HasPrefix(p, "/") || strings.HasPrefix(p, "\\") {
			continue
		}
		if len([]rune(p)) > 200 {
			p = string([]rune(p)[:200])
		}
		if seen[p] {
			continue
		}
		seen[p] = true
		out = append(out, p)
		if len(out) >= maxFallbackChangedPaths {
			break
		}
	}
	if len(out) == 0 {
		return "none"
	}
	return strings.Join(out, ", ")
}

func fallbackTools(stats []model.ToolStat) string {
	list := make([]model.ToolStat, 0, len(stats))
	counts := map[string]int{}
	for _, st := range stats {
		if st.Name == "" || st.Count <= 0 {
			continue
		}
		name := redact.Message(st.Name, 64)
		if name == "" {
			continue
		}
		counts[name] += st.Count
	}
	for name, count := range counts {
		list = append(list, model.ToolStat{Name: name, Count: count})
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].Count != list[j].Count {
			return list[i].Count > list[j].Count
		}
		return list[i].Name < list[j].Name
	})
	if len(list) > maxFallbackToolNames {
		list = list[:maxFallbackToolNames]
	}
	if len(list) == 0 {
		return "none"
	}
	parts := make([]string, 0, len(list))
	for _, st := range list {
		parts = append(parts, fmt.Sprintf("%s:%d", st.Name, st.Count))
	}
	return strings.Join(parts, ", ")
}
