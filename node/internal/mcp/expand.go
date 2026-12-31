package mcp

import (
	"errors"
	"fmt"
	"regexp"
	"sort"
	"strings"

	"collab/node/internal/redact"
)

var templateVarPattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)

// expandTemplate resolves ${VAR}, ${VAR:-default}, and $$ at connect time.
// It returns the expanded string and every resolved variable value that was
// referenced so callers can redact them from model-visible output.
func expandTemplate(raw string, lookup func(string) (string, bool)) (string, []string, error) {
	var b strings.Builder
	refs := make([]string, 0)
	for i := 0; i < len(raw); {
		if raw[i] != '$' {
			b.WriteByte(raw[i])
			i++
			continue
		}
		if i+1 >= len(raw) {
			b.WriteByte('$')
			i++
			continue
		}
		switch raw[i+1] {
		case '$':
			b.WriteByte('$')
			i += 2
		case '{':
			end := strings.IndexByte(raw[i+2:], '}')
			if end < 0 {
				return "", nil, errors.New("unterminated variable placeholder")
			}
			spec := raw[i+2 : i+2+end]
			i += 2 + end + 1
			name, def, hasDefault := strings.Cut(spec, ":-")
			if !templateVarPattern.MatchString(name) {
				return "", nil, errors.New("invalid variable placeholder name")
			}
			val, ok := lookup(name)
			if !ok || (hasDefault && val == "") {
				if !hasDefault {
					return "", nil, fmt.Errorf("unresolved variable %s", name)
				}
				val = def
			} else {
				refs = append(refs, val)
			}
			b.WriteString(val)
		default:
			b.WriteByte('$')
			i++
		}
	}
	return b.String(), refs, nil
}

// Redactor removes configured resolved secret values (>= 8 bytes) and generic
// credential patterns from text before it reaches a model.
type Redactor struct {
	secrets []string
}

// NewRedactor builds an immutable redactor from candidate secret values.
func NewRedactor(candidates []string) *Redactor {
	seen := map[string]bool{}
	out := make([]string, 0, len(candidates))
	for _, s := range candidates {
		if len(s) < 8 || seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	sort.Slice(out, func(i, j int) bool { return len(out[i]) > len(out[j]) })
	return &Redactor{secrets: out}
}

// Apply redacts fixed secret values then generic credential patterns.
func (r *Redactor) Apply(s string) string {
	if r != nil {
		for _, secret := range r.secrets {
			s = strings.ReplaceAll(s, secret, "[redacted]")
		}
	}
	return redact.String(s)
}
