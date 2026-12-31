package agent

import (
	"context"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"collab/node/internal/config"
)

func writeFakeOmpRPC(t *testing.T, body string) string {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "fake-omp-rpc")
	script := "#!/bin/sh\n" + body + "\n"
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestExecOmpRoleResolverQueriesGetState(t *testing.T) {
	bin := writeFakeOmpRPC(t, `model=""
while [ $# -gt 0 ]; do
  if [ "$1" = "--model" ]; then model="$2"; shift 2; continue; fi
  shift
done
printf '%s\n' '{"type":"ready","protocolVersion":1,"supportedProtocolVersions":[1],"maxFrameBytes":1048576,"maxReassembledFrameBytes":67108864}'
IFS= read -r line || true
case "$model" in
  '@smol') printf '%s\n' '{"type":"response","id":"role-state","command":"get_state","success":true,"data":{"model":{"provider":"opencode-go","id":"deepseek-v4.1-flash","name":"DeepSeek V4.1 Flash 1214","contextWindow":1000000},"thinkingLevel":"low"}}' ;;
  '@slow') printf '%s\n' '{"type":"response","id":"role-state","command":"get_state","success":true,"data":{"model":{"provider":"kimi-code","id":"k3.1-pro","name":"K3.1 Pro","contextWindow":1048576},"thinkingLevel":"max"}}' ;;
  *) printf '%s\n' '{"type":"response","id":"role-state","command":"get_state","success":false,"error":"unknown selector"}' ;;
esac`)
	resolver := ExecOmpRoleResolver{Binary: bin}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	got, err := resolver.ResolveModels(ctx, []string{"@smol", "@slow"})
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 {
		t.Fatalf("resolved = %+v", got)
	}
	if got["@smol"] != (OmpModelInfo{Provider: "opencode-go", ModelID: "deepseek-v4.1-flash", ModelName: "DeepSeek V4.1 Flash 1214", Effort: "low", ContextWindow: 1_000_000}) {
		t.Fatalf("@smol = %+v", got["@smol"])
	}
	if got["@slow"] != (OmpModelInfo{Provider: "kimi-code", ModelID: "k3.1-pro", ModelName: "K3.1 Pro", Effort: "max", ContextWindow: 1_048_576}) {
		t.Fatalf("@slow = %+v", got["@slow"])
	}
}

func TestExecOmpRoleResolverErrorsAndTimeout(t *testing.T) {
	t.Run("failed command response", func(t *testing.T) {
		bin := writeFakeOmpRPC(t, `printf '%s\n' '{"type":"ready","protocolVersion":1,"supportedProtocolVersions":[1],"maxFrameBytes":1048576,"maxReassembledFrameBytes":67108864}'
IFS= read -r line || true
printf '%s\n' '{"type":"response","id":"role-state","command":"get_state","success":false,"error":"boom"}'`)
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		if _, err := (ExecOmpRoleResolver{Binary: bin}).ResolveModels(ctx, []string{"@smol"}); err == nil {
			t.Fatal("expected resolver failure")
		}
	})
	t.Run("timeout kills and fails", func(t *testing.T) {
		bin := writeFakeOmpRPC(t, `sleep 5`)
		ctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
		defer cancel()
		start := time.Now()
		_, err := (ExecOmpRoleResolver{Binary: bin}).ResolveModels(ctx, []string{"@smol"})
		if err == nil {
			t.Fatal("expected timeout failure")
		}
		if elapsed := time.Since(start); elapsed > 2*time.Second {
			t.Fatalf("resolver timeout cleanup took %v", elapsed)
		}
	})
}

func TestOmpLaunchArgsResolvedModelStillUsesRole(t *testing.T) {
	sessionDir := t.TempDir()
	rec := launchRec(t, "omp-good", "deepseek-v4.1-flash", "high", config.PromptForProfileID("good"))
	rec.OmpResolvedModel = true
	args, err := buildOmpLaunchArgs(rec, sessionDir, rec.ProfilePrompt)
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		"--mode", "rpc", "--no-ui", "--cwd", rec.ProjectRoot,
		"--session-id", rec.SessionID, "--session-dir", sessionDir,
		"--model", "@task", "--thinking", "high", "--append-system-prompt", rec.ProfilePrompt,
	}
	if !slices.Equal(args, want) {
		t.Fatalf("args = %v\nwant %v", args, want)
	}
	if strings.Contains(strings.Join(args, " "), "deepseek-v4.1-flash") {
		t.Fatalf("resolved model leaked into launch args: %v", args)
	}
	if role := config.OmpRoleForProfileID(rec.ProfileID); role != "task" {
		t.Fatalf("role = %q", role)
	}
}
