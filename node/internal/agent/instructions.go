package agent

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"strings"
	"unicode/utf8"
)

const (
	maxProjectInstructionFileBytes = 256 << 10
	maxProjectInstructionsBytes    = 512 << 10
)

type projectInstructionSource struct {
	label string
	path  string
}

// Project instruction files are fixed root-relative names. They are read
// through os.Root so client paths and symlink escapes are never accepted.
var projectInstructionSources = []projectInstructionSource{
	{label: "AGENTS.md", path: "AGENTS.md"},
	{label: ".agents/AGENTS.md", path: ".agents/AGENTS.md"},
}

type projectInstruction struct {
	label   string
	content string
}

func loadProjectInstructions(rootPath string) ([]projectInstruction, error) {
	root, err := os.OpenRoot(rootPath)
	if err != nil {
		return nil, errors.New("project instructions: frozen project root is unavailable")
	}
	defer root.Close()
	return loadProjectInstructionsRoot(root)
}

func loadProjectInstructionsRoot(root *os.Root) ([]projectInstruction, error) {
	out := make([]projectInstruction, 0, len(projectInstructionSources))
	for _, source := range projectInstructionSources {
		data, present, err := readProjectInstructionFile(root, source)
		if err != nil {
			return nil, err
		}
		if !present || len(bytes.TrimSpace(data)) == 0 {
			continue
		}
		out = append(out, projectInstruction{label: source.label, content: string(data)})
	}
	return out, nil
}

func readProjectInstructionFile(root *os.Root, source projectInstructionSource) ([]byte, bool, error) {
	info, err := root.Stat(source.path)
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, false, nil
		}
		return nil, false, projectInstructionError(source.label, err)
	}
	if !info.Mode().IsRegular() {
		return nil, false, fmt.Errorf("project instructions %s: not a regular file", source.label)
	}
	if info.Size() > maxProjectInstructionFileBytes {
		return nil, false, fmt.Errorf("project instructions %s: exceeds the %d byte limit", source.label, maxProjectInstructionFileBytes)
	}
	f, err := root.Open(source.path)
	if err != nil {
		return nil, false, projectInstructionError(source.label, err)
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil {
		return nil, false, fmt.Errorf("project instructions %s: unable to inspect file", source.label)
	}
	if !opened.Mode().IsRegular() {
		return nil, false, fmt.Errorf("project instructions %s: not a regular file", source.label)
	}
	if opened.Size() > maxProjectInstructionFileBytes {
		return nil, false, fmt.Errorf("project instructions %s: exceeds the %d byte limit", source.label, maxProjectInstructionFileBytes)
	}
	data, err := io.ReadAll(io.LimitReader(f, maxProjectInstructionFileBytes+1))
	if err != nil {
		return nil, false, projectInstructionError(source.label, err)
	}
	if int64(len(data)) > maxProjectInstructionFileBytes {
		return nil, false, fmt.Errorf("project instructions %s: exceeds the %d byte limit", source.label, maxProjectInstructionFileBytes)
	}
	if bytes.IndexByte(data, 0) >= 0 {
		return nil, false, fmt.Errorf("project instructions %s: contains NUL byte", source.label)
	}
	if !utf8.Valid(data) {
		return nil, false, fmt.Errorf("project instructions %s: not valid UTF-8 text", source.label)
	}
	return data, true, nil
}

func projectInstructionError(label string, err error) error {
	reason := "cannot be accessed"
	switch {
	case errors.Is(err, fs.ErrPermission):
		reason = "permission denied"
	case errors.Is(err, fs.ErrNotExist):
		reason = "not found"
	case errors.Is(err, fs.ErrInvalid):
		reason = "invalid path"
	default:
		msg := strings.ToLower(err.Error())
		switch {
		case strings.Contains(msg, "escape"):
			reason = "escapes project root"
		case strings.Contains(msg, "too many levels of symbolic links") || strings.Contains(msg, "symlink"):
			reason = "invalid symbolic link"
		case strings.Contains(msg, "not a directory"):
			reason = "not a directory"
		}
	}
	return fmt.Errorf("project instructions %s: %s", label, reason)
}

// formatProjectInstructions renders loaded files in fixed order with clear
// source labels. Empty sections are never emitted.
func formatProjectInstructions(files []projectInstruction) (string, error) {
	if len(files) == 0 {
		return "", nil
	}
	var b strings.Builder
	b.WriteString("## Project instructions\n\n")
	b.WriteString("The following project instructions were loaded automatically from the project root.\n")
	for _, file := range files {
		b.WriteString("\n### Source: ")
		b.WriteString(file.label)
		b.WriteString("\n\n")
		b.WriteString(file.content)
		if !strings.HasSuffix(file.content, "\n") {
			b.WriteByte('\n')
		}
	}
	section := b.String()
	if len(section) > maxProjectInstructionsBytes {
		return "", fmt.Errorf("project instructions: combined size exceeds the %d byte limit", maxProjectInstructionsBytes)
	}
	return section, nil
}
