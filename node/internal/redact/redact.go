// Package redact removes common credential shapes from node logs and Worker
// errors. It is defense in depth, not a substitute for never logging secrets.
package redact

import (
	"regexp"
	"strings"
)

var (
	reBearer = regexp.MustCompile(`(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]+`)
	reKV     = regexp.MustCompile(`(?i)\b(api[_-]?key|token|secret|password|authorization)\s*[:=]\s*["']?[^\s"'&,;]+`)
	rePrefix = regexp.MustCompile(`\b(?:sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|xoxb-[A-Za-z0-9-]{8,})`)
)

// String removes common bearer/API-key/token shapes and normalizes whitespace
// only where callers are logging. Newlines are preserved for message content.
func String(s string) string {
	s = reBearer.ReplaceAllString(s, "$1 [redacted]")
	s = reKV.ReplaceAllString(s, "$1=[redacted]")
	s = rePrefix.ReplaceAllString(s, "[redacted]")
	return s
}

// Bounded returns a redacted, single-line-safe, length-bounded message.
func Bounded(s string, max int) string {
	s = strings.Map(func(r rune) rune {
		if r == '\n' || r == '\r' || r == '\t' {
			return ' '
		}
		return r
	}, String(s))
	if max > 0 && len(s) > max {
		trim := max
		for trim > 0 && !isRuneStart(s[trim]) {
			trim--
		}
		s = s[:trim] + "…"
	}
	return s
}

func isRuneStart(b byte) bool { return b&0xC0 != 0x80 }

var reAbsPath = regexp.MustCompile(`(^|[\s:=("'])/[^\s"'<>),;]+`)

// Error returns a redacted, bounded, single-line error string with absolute
// filesystem paths removed for diagnostic logs. It is still not intended for
// model/tool output; callers log only operational error metadata.
func Error(err error) string {
	if err == nil {
		return ""
	}
	return Message(err.Error(), 500)
}

// Message redacts credentials and absolute filesystem paths, normalizes to a
// single bounded line, and is used for public safe errors and diagnostic logs.
func Message(value string, max int) string {
	s := Bounded(value, max)
	return reAbsPath.ReplaceAllString(s, "${1}[path]")
}
