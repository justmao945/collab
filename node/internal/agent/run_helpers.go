package agent

import (
	"time"
	"unicode/utf8"

	"collab/node/internal/artifacts"
	"collab/node/internal/config"
	"collab/node/internal/redact"
	"collab/node/internal/tools"
)

// prepareArtifactsDir creates this Worker's deliverables directory best-effort.
// A failure is logged as a bounded warning and returns "" so the Worker keeps
// running without artifacts guidance instead of failing to start.
func (a *workerRuntime) prepareArtifactsDir() string {
	dir, err := artifacts.EnsureDir(a.sup.st.CanonicalDataDir(), a.id)
	if err != nil {
		a.log("warning", "artifacts dir unavailable: "+redact.Bounded(err.Error(), 200))
		return ""
	}
	return dir
}

func toolLimitsFromConfig(l config.LimitsConfig) tools.Limits {
	limits := tools.DefaultLimits()
	if l.MaxReadBytes > 0 {
		limits.MaxReadBytes = l.MaxReadBytes
	}
	if l.MaxReadLines > 0 {
		limits.MaxReadLines = l.MaxReadLines
	}
	if l.MaxReadFileBytes > 0 {
		limits.MaxReadFileBytes = l.MaxReadFileBytes
	}
	if l.MaxDirectoryEntries > 0 {
		limits.MaxDirectoryEntries = l.MaxDirectoryEntries
	}
	if l.ToolTimeoutSeconds > 0 {
		limits.CommandTimeout = time.Duration(l.ToolTimeoutSeconds) * time.Second
	}
	if l.AbortGraceSeconds > 0 {
		limits.AbortGrace = time.Duration(l.AbortGraceSeconds) * time.Second
	}
	return limits
}

func truncateResult(content string) string {
	if len(content) <= maxResultBytes {
		return content
	}
	cut := maxResultBytes
	for cut > 0 && !utf8.RuneStart(content[cut]) {
		cut--
	}
	return content[:cut] + "…"
}
