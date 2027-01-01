package api

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"

	"collab/node/internal/redact"
	"collab/node/internal/store"
)

const (
	projectSearchMaxPathBytes   = 1024
	projectSearchMaxOutputBytes = 64 << 10
	projectSearchMaxStderrBytes = 4 << 10
	projectGitMaxLog            = 50
	projectSearchHeadMaxBytes   = 4096
	projectSearchPackedMaxBytes = 1 << 20
)

// projectGitTimeout is a package variable so tests can bound git execution cheaply.
var projectGitTimeout = projectSearchDeadline

var projectGitRefPattern = regexp.MustCompile(`^[A-Za-z0-9._/-]{1,80}$`)

type projectGitRequest struct {
	ProjectID string `json:"projectId"`
	NodeID    string `json:"nodeId"`
	Command   string `json:"command"`
	Path      string `json:"path"`
	Ref       string `json:"ref"`
	Limit     int    `json:"limit"`
}

type projectGitFile struct {
	Path   string `json:"path"`
	Status string `json:"status"`
}

type projectGitResponse struct {
	Branch    string           `json:"branch"`
	Head      string           `json:"head"`
	Text      string           `json:"text"`
	Truncated bool             `json:"truncated"`
	Files     []projectGitFile `json:"files,omitempty"`
}

type gitRunOutput struct {
	stdout    string
	stderr    string
	truncated bool
	timedOut  bool
	err       error
}

// handleProjectGit serves the sealed read-only POST /v1/project/git route. Only
// allowlisted status/diff/log commands run at the real project root with a
// minimal environment, a 10 s deadline, process-group kill and a 64 KiB cap.
func (s *Node) handleProjectGit(w http.ResponseWriter, r *http.Request) {
	var req projectGitRequest
	if err := decodeStrict(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.ProjectID = strings.TrimSpace(req.ProjectID)
	req.Command = strings.TrimSpace(req.Command)
	req.Path = strings.TrimSpace(req.Path)
	req.Ref = strings.TrimSpace(req.Ref)
	if req.ProjectID == "" {
		writeError(w, 400, "invalid_request", "projectId is required")
		return
	}
	if req.Command != "status" && req.Command != "diff" && req.Command != "log" {
		writeError(w, 400, "invalid_request", "command must be status, diff or log")
		return
	}
	if len(req.Path) > projectSearchMaxPathBytes {
		writeError(w, 400, "invalid_request", "path exceeds 1024 bytes")
		return
	}
	if req.Ref != "" && req.Command == "status" {
		writeError(w, 400, "invalid_request", "ref is only valid for diff or log")
		return
	}
	if req.Limit < 0 || req.Limit > projectGitMaxLog {
		writeError(w, 400, "invalid_request", "limit must be 1-50")
		return
	}
	if err := validateGitRef(req.Ref); err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	project, err := s.st.GetProject(req.ProjectID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "project_not_found", "project not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	root, err := os.OpenRoot(project.Root)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to open project root")
		return
	}
	defer root.Close()
	cleanPath, err := validateGitPath(root, req.Path)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	if err := requireRealGitDir(root); err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	args, err := gitArgsFor(req.Command, cleanPath, req.Ref, req.Limit)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	run := runAllowedGit(root, args, projectGitTimeout)
	if run.timedOut {
		writeError(w, 504, "git_timeout", "git command timed out")
		return
	}
	if run.err != nil {
		if errors.Is(run.err, exec.ErrNotFound) {
			writeError(w, 500, "internal_error", "git is unavailable")
			return
		}
		msg := strings.TrimSpace(run.stderr)
		if msg == "" {
			msg = "git command failed"
		}
		writeError(w, 400, "invalid_request", redact.Message(msg, 400))
		return
	}
	branch, head := readGitHead(root)
	out := projectGitResponse{
		Branch:    branch,
		Head:      head,
		Text:      "",
		Truncated: run.truncated,
	}
	if req.Command == "status" {
		out.Files = parseGitStatus(run.stdout, run.truncated)
		writeJSON(w, 200, out)
		return
	}
	text := redact.String(run.stdout)
	if len(text) > projectSearchMaxOutputBytes {
		text = text[:projectSearchMaxOutputBytes]
		out.Truncated = true
	}
	out.Text = text
	writeJSON(w, 200, out)
}

// validateGitPath validates an optional relative project path/pathspec without
// leaving the root: absolute paths, "..", ".git" and controls are rejected,
// and the target must exist via root.Stat.
func validateGitPath(root *os.Root, raw string) (string, error) {
	raw = strings.TrimSpace(strings.ReplaceAll(raw, "\\", "/"))
	if raw == "" {
		return "", nil
	}
	if len(raw) > projectSearchMaxPathBytes {
		return "", errors.New("path exceeds 1024 bytes")
	}
	for _, r := range raw {
		if r == 0 || (r < 0x20 && r != '\t') || r == 0x7f {
			return "", errors.New("path contains control characters")
		}
	}
	if strings.HasPrefix(raw, "/") || filepath.IsAbs(raw) {
		return "", errors.New("absolute paths are not allowed")
	}
	for _, part := range strings.Split(raw, "/") {
		if part == ".." {
			return "", errors.New("path escapes the project root")
		}
		if part == ".git" {
			return "", errors.New("path must not reference .git")
		}
	}
	clean := path.Clean(raw)
	if clean == "." || clean == ".." || strings.HasPrefix(clean, "../") || strings.HasPrefix(clean, "/") {
		return "", errors.New("path escapes the project root")
	}
	for _, part := range strings.Split(clean, "/") {
		if part == ".git" {
			return "", errors.New("path must not reference .git")
		}
	}
	info, err := root.Stat(clean)
	if err != nil {
		return "", errors.New("path does not exist in the project")
	}
	if !info.IsDir() && !info.Mode().IsRegular() {
		return "", errors.New("path must be a regular file or directory")
	}
	return clean, nil
}

func validateGitRef(ref string) error {
	if ref == "" {
		return nil
	}
	if strings.HasPrefix(ref, "-") || !projectGitRefPattern.MatchString(ref) {
		return errors.New("ref must match ^[A-Za-z0-9._/-]{1,80}$ and must not start with -")
	}
	return nil
}

// requireRealGitDir rejects worktrees/submodules where .git is a file or
// symlink, and anything that is not a real directory under the project root.
func requireRealGitDir(root *os.Root) error {
	info, err := root.Lstat(".git")
	if err != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return errors.New("project is not a git repository")
	}
	return nil
}

func gitGlobalArgs() []string {
	return []string{
		"--no-pager",
		"-c", "core.fsmonitor=false",
		"-c", "core.untrackedCache=false",
		"-c", "diff.external=",
		"-c", "core.hooksPath=/dev/null",
	}
}

// gitArgsFor allows only status --porcelain=v1 -z, diff and log commands.
func gitArgsFor(command, pathFilter, ref string, limit int) ([]string, error) {
	args := append([]string{}, gitGlobalArgs()...)
	switch command {
	case "status":
		if ref != "" {
			return nil, errors.New("ref is not supported for status")
		}
		args = append(args, "status", "--porcelain=v1", "-z")
	case "diff":
		args = append(args, "diff", "--no-ext-diff", "--no-textconv", "--no-color")
		if ref != "" {
			args = append(args, ref)
		}
	case "log":
		n := limit
		if n <= 0 || n > projectGitMaxLog {
			n = projectGitMaxLog
		}
		args = append(args, "log", "--oneline", "-n", strconv.Itoa(n))
		if ref != "" {
			args = append(args, ref)
		}
	default:
		return nil, errors.New("git command is not allowed")
	}
	if pathFilter != "" {
		args = append(args, "--", pathFilter)
	}
	return args, nil
}

func gitSafeEnv() []string {
	pathValue := os.Getenv("PATH")
	if pathValue == "" {
		pathValue = "/usr/local/bin:/usr/bin:/bin"
	}
	return []string{
		"PATH=" + pathValue,
		"GIT_CONFIG_NOSYSTEM=1",
		"GIT_CONFIG_GLOBAL=/dev/null",
		"GIT_TERMINAL_PROMPT=0",
		"GIT_OPTIONAL_LOCKS=0",
		"LC_ALL=C",
	}
}

type cappedBuffer struct {
	buf       bytes.Buffer
	max       int
	truncated bool
}

func (b *cappedBuffer) Write(p []byte) (int, error) {
	n := len(p)
	if b.buf.Len() < b.max {
		remain := b.max - b.buf.Len()
		if len(p) > remain {
			_, _ = b.buf.Write(p[:remain])
			b.truncated = true
		} else {
			_, _ = b.buf.Write(p)
		}
	} else if len(p) > 0 {
		b.truncated = true
	}
	return n, nil
}

func runAllowedGit(root *os.Root, args []string, timeout time.Duration) gitRunOutput {
	if timeout <= 0 {
		timeout = projectSearchDeadline
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = root.Name()
	cmd.Env = gitSafeEnv()
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
		if errors.Is(err, syscall.ESRCH) {
			return nil
		}
		return err
	}
	cmd.WaitDelay = time.Second
	out := &cappedBuffer{max: projectSearchMaxOutputBytes}
	errOut := &cappedBuffer{max: projectSearchMaxStderrBytes}
	cmd.Stdout = out
	cmd.Stderr = errOut
	err := cmd.Run()
	return gitRunOutput{
		stdout:    out.buf.String(),
		stderr:    errOut.buf.String(),
		truncated: out.truncated,
		timedOut:  ctx.Err() == context.DeadlineExceeded,
		err:       err,
	}
}

func parseGitStatus(out string, truncated bool) []projectGitFile {
	files := make([]projectGitFile, 0)
	tokens := strings.Split(out, "\x00")
	if truncated && len(tokens) > 0 {
		tokens = tokens[:len(tokens)-1]
	}
	for i := 0; i < len(tokens); i++ {
		token := tokens[i]
		if len(token) < 4 {
			continue
		}
		xy := token[:2]
		rel := token[3:]
		if strings.ContainsAny(xy, "RC") && i+1 < len(tokens) {
			i++
		}
		clean := cleanGitRelative(rel)
		if clean == "" {
			continue
		}
		files = append(files, projectGitFile{
			Path:   redact.String(clean),
			Status: strings.TrimSpace(xy),
		})
	}
	return files
}

func cleanGitRelative(raw string) string {
	if raw == "" || strings.ContainsRune(raw, 0) || strings.ContainsRune(raw, '\n') {
		return ""
	}
	raw = strings.TrimPrefix(raw, "./")
	if strings.HasPrefix(raw, "/") || filepath.IsAbs(raw) {
		return ""
	}
	for _, part := range strings.Split(raw, "/") {
		if part == ".." || part == ".git" {
			return ""
		}
	}
	clean := path.Clean(raw)
	if clean == "." || clean == ".." || strings.HasPrefix(clean, "../") || strings.HasPrefix(clean, "/") {
		return ""
	}
	return clean
}

func readSmallRootFile(root *os.Root, name string, max int64) ([]byte, error) {
	info, err := root.Lstat(name)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Mode()&os.ModeSymlink != 0 || info.Size() > max {
		return nil, errors.New("file is not a bounded regular file")
	}
	f, err := root.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, max+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > max {
		return nil, errors.New("file exceeds cap")
	}
	return data, nil
}

func readGitHead(root *os.Root) (string, string) {
	data, err := readSmallRootFile(root, ".git/HEAD", projectSearchHeadMaxBytes)
	if err != nil {
		return "", ""
	}
	line := strings.TrimSpace(string(data))
	if strings.HasPrefix(line, "ref: ") {
		ref := strings.TrimSpace(strings.TrimPrefix(line, "ref: "))
		branch := ""
		if strings.HasPrefix(ref, "refs/heads/") {
			branch = safeGitToken(strings.TrimPrefix(ref, "refs/heads/"))
		}
		return branch, resolveGitRef(root, ref)
	}
	if isHexRef(line) {
		return "", safeGitToken(line)
	}
	return "", ""
}

func resolveGitRef(root *os.Root, ref string) string {
	if !strings.HasPrefix(ref, "refs/") || strings.Contains(ref, "..") || strings.ContainsRune(ref, 0) {
		return ""
	}
	if data, err := readSmallRootFile(root, ".git/"+ref, 256); err == nil {
		hash := strings.TrimSpace(string(data))
		if isHexRef(hash) {
			return hash
		}
	}
	packed, err := readSmallRootFile(root, ".git/packed-refs", projectSearchPackedMaxBytes)
	if err != nil {
		return ""
	}
	for _, raw := range strings.Split(string(packed), "\n") {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "^") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) == 2 && fields[1] == ref && isHexRef(fields[0]) {
			return fields[0]
		}
	}
	return ""
}

func isHexRef(value string) bool {
	if len(value) < 7 || len(value) > 64 {
		return false
	}
	for _, r := range value {
		if (r < '0' || r > '9') && (r < 'a' || r > 'f') && (r < 'A' || r > 'F') {
			return false
		}
	}
	return true
}

func safeGitToken(value string) string {
	value = strings.TrimSpace(redact.String(value))
	if len(value) > 256 {
		value = value[:256]
	}
	for _, r := range value {
		if r < 0x20 || r == 0x7f {
			return ""
		}
	}
	return value
}
