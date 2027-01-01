package api

import (
	"encoding/json"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type gitResponse struct {
	Branch    string           `json:"branch"`
	Head      string           `json:"head"`
	Text      string           `json:"text"`
	Truncated bool             `json:"truncated"`
	Files     []projectGitFile `json:"files"`
}

func fakeProjectGit(t *testing.T, script string) {
	t.Helper()
	dir := t.TempDir()
	bin := filepath.Join(dir, "git")
	if err := os.WriteFile(bin, []byte("#!/bin/sh\n"+script+"\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir+string(os.PathListSeparator)+os.Getenv("PATH"))
}

func fakeGitDir(t *testing.T, env *apiEnv) {
	t.Helper()
	if err := os.MkdirAll(filepath.Join(env.project, ".git"), 0o700); err != nil {
		t.Fatal(err)
	}
}

func postProjectGit(t *testing.T, env *apiEnv, body map[string]any) (int, []byte) {
	t.Helper()
	return env.do(http.MethodPost, "/v1/project/git", body, env.token)
}

func TestProjectGitRejectsNonAllowlistedCommandsAndUnsafeRefs(t *testing.T) {
	env := newAPIEnv(t)
	fakeGitDir(t, env)
	if status, _ := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "git_push",
	}); status != 400 {
		t.Fatalf("non-allowlisted command status=%d", status)
	}
	if _, err := gitArgsFor("git_push", "", "", 0); err == nil {
		t.Fatal("git_push must be rejected by the command allowlist")
	}
	if _, err := gitArgsFor("push", "", "", 0); err == nil {
		t.Fatal("unexpected git command accepted")
	}
	for _, ref := range []string{"-c", "--output=/tmp/x", "bad ref", "ref~1", strings.Repeat("a", 81)} {
		if status, raw := postProjectGit(t, env, map[string]any{
			"projectId": "demo", "command": "log", "ref": ref,
		}); status != 400 {
			t.Fatalf("bad ref %q status=%d body=%s", ref, status, raw)
		}
	}
	if status, _ := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "status", "ref": "main",
	}); status != 400 {
		t.Fatalf("status ref status=%d", status)
	}
	if status, _ := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "log", "limit": 51,
	}); status != 400 {
		t.Fatalf("log limit > 50 status=%d", status)
	}
	if status, _ := env.do(http.MethodGet, "/v1/project/git", nil, env.token); status != 405 {
		t.Fatalf("GET project git status=%d", status)
	}
	if status, _ := env.do(http.MethodPost, "/v1/project/git", map[string]any{
		"projectId": "demo", "command": "status",
	}, ""); status != 401 {
		t.Fatalf("unauthenticated project git status=%d", status)
	}
}

func TestProjectGitRejectsGitFileAndEscapingPaths(t *testing.T) {
	env := newAPIEnv(t)
	writeProjectFile(t, env.project, ".git", []byte("gitdir: /outside/worktree\n"))
	if status, raw := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "status",
	}); status != 400 {
		t.Fatalf(".git file worktree status=%d body=%s", status, raw)
	}
	if err := os.Remove(filepath.Join(env.project, ".git")); err != nil {
		t.Fatal(err)
	}
	fakeGitDir(t, env)
	for _, path := range []string{"../outside", "/abs", ".git", ".git/config"} {
		if status, raw := postProjectGit(t, env, map[string]any{
			"projectId": "demo", "command": "status", "path": path,
		}); status != 400 {
			t.Fatalf("unsafe path %q status=%d body=%s", path, status, raw)
		}
	}
	if status, _ := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "status", "extra": true,
	}); status != 400 {
		t.Fatalf("extra field status=%d", status)
	}
	if status, _ := postProjectGit(t, env, map[string]any{
		"projectId": "missing", "command": "status",
	}); status != 404 {
		t.Fatalf("missing project status=%d", status)
	}
}

func TestProjectGitEnvAllowlistExcludesSecrets(t *testing.T) {
	env := newAPIEnv(t)
	fakeProjectGit(t, "env")
	t.Setenv("COLLAB_SECRET_TOKEN", "leaked-secret-value")
	t.Setenv("KIMI_API_KEY", "sk-leaked-secret")
	root, err := os.OpenRoot(env.project)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	args, err := gitArgsFor("log", "", "", 5)
	if err != nil {
		t.Fatal(err)
	}
	run := runAllowedGit(root, args, 2*time.Second)
	if run.err != nil {
		t.Fatalf("fake git failed: %v %s", run.err, run.stderr)
	}
	if strings.Contains(run.stdout, "leaked-secret") || strings.Contains(run.stdout, "KIMI_API_KEY") ||
		strings.Contains(run.stdout, "HOME=") {
		t.Fatalf("git env leaked: %s", run.stdout)
	}
	for _, want := range []string{
		"GIT_CONFIG_NOSYSTEM=1", "GIT_CONFIG_GLOBAL=/dev/null",
		"GIT_TERMINAL_PROMPT=0", "GIT_OPTIONAL_LOCKS=0", "LC_ALL=C", "PATH=",
	} {
		if !strings.Contains(run.stdout, want) {
			t.Fatalf("git env missing %q: %s", want, run.stdout)
		}
	}
}

func TestProjectGitTimeoutKillsProcessGroup(t *testing.T) {
	env := newAPIEnv(t)
	fakeGitDir(t, env)
	fakeProjectGit(t, "sleep 5")
	previous := projectGitTimeout
	projectGitTimeout = 150 * time.Millisecond
	defer func() { projectGitTimeout = previous }()
	start := time.Now()
	status, raw := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "status",
	})
	if status != 504 || !strings.Contains(string(raw), "git_timeout") {
		t.Fatalf("timeout status=%d body=%s", status, raw)
	}
	if time.Since(start) > 3*time.Second {
		t.Fatalf("timeout took too long: %v", time.Since(start))
	}
}

func TestProjectGitTruncatesOutputAt64KiB(t *testing.T) {
	env := newAPIEnv(t)
	fakeGitDir(t, env)
	fakeProjectGit(t, "i=0; while [ $i -lt 4000 ]; do printf 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'; i=$((i+1)); done")
	status, raw := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "log", "limit": 5,
	})
	var resp gitResponse
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatalf("decode: %v raw=%s", err, raw)
	}
	if status != 200 || !resp.Truncated {
		t.Fatalf("git truncate status=%d body-len=%d", status, len(raw))
	}
	if len(resp.Text) > projectSearchMaxOutputBytes {
		t.Fatalf("git text len=%d", len(resp.Text))
	}
}

func TestProjectGitRedactsSecretsInOutput(t *testing.T) {
	env := newAPIEnv(t)
	fakeGitDir(t, env)
	fakeProjectGit(t, "printf 'sk-abcdefghijklmnop Bearer abc.def-ghi token=topsecret\\n'")
	status, raw := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "log",
	})
	if status != 200 || strings.Contains(string(raw), "sk-abcdefghijklmnop") ||
		strings.Contains(string(raw), "abc.def-ghi") || strings.Contains(string(raw), "topsecret") {
		t.Fatalf("git output leaked secret status=%d raw=%s", status, raw)
	}
	if !strings.Contains(string(raw), "[redacted]") {
		t.Fatalf("git output not redacted: %s", raw)
	}
}

func TestProjectGitRealRepositoryStatusDiffLog(t *testing.T) {
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git not installed")
	}
	env := newAPIEnv(t)
	runGit := func(args ...string) {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = env.project
		cmd.Env = append(os.Environ(),
			"GIT_AUTHOR_NAME=Test", "GIT_AUTHOR_EMAIL=test@example.com",
			"GIT_COMMITTER_NAME=Test", "GIT_COMMITTER_EMAIL=test@example.com",
		)
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v %s", args, err, out)
		}
	}
	runGit("init", "-q")
	writeProjectFile(t, env.project, "tracked.txt", []byte("one\n"))
	runGit("add", "tracked.txt")
	runGit("commit", "-q", "-m", "initial")
	writeProjectFile(t, env.project, "tracked.txt", []byte("two\n"))

	status, raw := postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "status",
	})
	var statusResp gitResponse
	if err := json.Unmarshal(raw, &statusResp); err != nil || status != 200 {
		t.Fatalf("status=%d err=%v body=%s", status, err, raw)
	}
	if statusResp.Head == "" || len(statusResp.Files) == 0 {
		t.Fatalf("git status body=%s", raw)
	}
	if statusResp.Files[0].Path != "tracked.txt" {
		t.Fatalf("status file=%+v", statusResp.Files[0])
	}

	status, raw = postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "diff", "path": "tracked.txt",
	})
	var diffResp gitResponse
	if err := json.Unmarshal(raw, &diffResp); err != nil || status != 200 {
		t.Fatalf("diff status=%d body=%s", status, raw)
	}
	if !strings.Contains(diffResp.Text, "-one") || !strings.Contains(diffResp.Text, "+two") {
		t.Fatalf("diff text=%q", diffResp.Text)
	}

	status, raw = postProjectGit(t, env, map[string]any{
		"projectId": "demo", "command": "log", "limit": 5, "ref": "HEAD",
	})
	var logResp gitResponse
	if err := json.Unmarshal(raw, &logResp); err != nil || status != 200 {
		t.Fatalf("log status=%d body=%s", status, raw)
	}
	if !strings.Contains(logResp.Text, "initial") || logResp.Branch == "" {
		t.Fatalf("log text=%q branch=%q", logResp.Text, logResp.Branch)
	}
}
