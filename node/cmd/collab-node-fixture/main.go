// Command collab-node-fixture runs an in-process Collab Agent Node with a
// deterministic fake model provider for Android emulator integration tests.
// The production binary contains only the allowlisted HTTPS provider client;
// this test command never calls a real provider and removes temporary
// directories on exit.
//
// It listens on a host port, publishes a plaintext HTTP publicOrigin reachable
// from the Android emulator (default http://10.0.2.2:<port>), seeds settings,
// a fixture project, built-in task profile/models, and one short-lived pairing
// code through the store, and writes a JSON descriptor containing the exact QR
// payload. Node Config is on the paired mobile app over authenticated /v1.
//
// The fixture runs in the foreground until SIGINT/SIGTERM (or until the node
// listener fails). It does not leave a background node behind.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"collab/node/internal/api"
	"collab/node/internal/config"
	"collab/node/internal/fakeprovider"
	"collab/node/internal/store"
)

const defaultModelAlias = "deepseek-v4.1-flash"

type readyDescriptor struct {
	Origin           string `json:"origin"`
	Listen           string `json:"listen"`
	QRPayload        string `json:"qrPayload"`
	PairingExpiresAt string `json:"pairingExpiresAt"`
	NodeName         string `json:"nodeName"`
	ProjectID        string `json:"projectId"`
	ProjectRoot      string `json:"projectRoot"`
	ProfileID        string `json:"profileId"`
	ModelAlias       string `json:"modelAlias"`
	DataDir          string `json:"dataDir"`
	FakeProvider     bool   `json:"fakeProvider"`
	Note             string `json:"note"`
}

func main() {
	readyFile := flag.String("ready-file", "", "write the JSON descriptor here (0600); if empty it is printed as one line to stdout")
	originHost := flag.String("origin-host", "10.0.2.2", "host used in publicOrigin and the pairing QR (10.0.2.2 is the Android emulator host loopback alias)")
	listenHost := flag.String("listen-host", "127.0.0.1", "host interface for collab-node to listen on (keep 127.0.0.1 for the emulator; use 0.0.0.0 for a physical device)")
	projectRoot := flag.String("project", "", "existing project root to serve (default: temporary sample project)")
	dataDir := flag.String("data-dir", "", "node dataDir (default: temporary directory)")
	nodeName := flag.String("name", "emulator fixture", "node name shown in pairing and mobile Node Config")
	pairingTTL := flag.Int("pairing-ttl-seconds", 900, "one-time pairing code lifetime in seconds")
	flag.Parse()

	if err := run(*readyFile, *originHost, *listenHost, *projectRoot, *dataDir, *nodeName, *pairingTTL); err != nil {
		fmt.Fprintln(os.Stderr, "collab-node-fixture:", err)
		os.Exit(1)
	}
}

func run(readyFile, originHost, listenHost, projectRoot, dataDir, nodeName string, pairingTTL int) error {
	if strings.TrimSpace(originHost) == "" || strings.TrimSpace(listenHost) == "" {
		return errors.New("origin-host and listen-host must be non-empty")
	}
	if pairingTTL < 10 || pairingTTL > 3600 {
		return errors.New("pairing-ttl-seconds must be between 10 and 3600")
	}
	tempRoot, err := os.MkdirTemp("", "collab-node-fixture-*")
	if err != nil {
		return fmt.Errorf("create temp dir: %w", err)
	}
	defer os.RemoveAll(tempRoot)

	if projectRoot == "" {
		projectRoot = filepath.Join(tempRoot, "project")
		if err := createSampleProject(projectRoot); err != nil {
			return err
		}
	} else if abs, err := filepath.Abs(projectRoot); err == nil {
		projectRoot = abs
	}
	if info, err := os.Stat(projectRoot); err != nil || !info.IsDir() {
		return fmt.Errorf("project root %q is not an existing directory", projectRoot)
	}
	if dataDir == "" {
		dataDir = filepath.Join(tempRoot, "data")
	} else if abs, err := filepath.Abs(dataDir); err == nil {
		dataDir = abs
	}

	deviceLn, err := net.Listen("tcp", net.JoinHostPort(listenHost, "0"))
	if err != nil {
		return fmt.Errorf("listen on %s: %w", listenHost, err)
	}
	defer deviceLn.Close()
	tcpAddr, ok := deviceLn.Addr().(*net.TCPAddr)
	if !ok {
		return fmt.Errorf("listener address %q is not TCP", deviceLn.Addr())
	}
	port := strconv.Itoa(tcpAddr.Port)
	listenAddr := net.JoinHostPort(listenHost, port)
	origin := "http://" + net.JoinHostPort(originHost, port)

	limits := config.DefaultLimits()
	limits.PairingCodeTTLSeconds = pairingTTL
	limits.ToolTimeoutSeconds = 10
	limits.AbortGraceSeconds = 5
	limits.EventRetention = 200
	limits.EventReplayLimit = 100
	if err := config.ValidateLimits(limits); err != nil {
		return fmt.Errorf("fixture limits: %w", err)
	}

	st, err := store.Open(dataDir, limits.EventRetention, limits.LogRetention, limits.MaxProfiles, limits.MaxDevices)
	if err != nil {
		return fmt.Errorf("open store: %w", err)
	}
	var node *api.Node
	var httpServer *http.Server
	var cleanupOnce sync.Once
	cleanup := func() {
		cleanupOnce.Do(func() {
			if httpServer != nil {
				ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
				defer cancel()
				if err := httpServer.Shutdown(ctx); err != nil {
					_ = httpServer.Close()
				}
			}
			if node != nil {
				node.Shutdown()
			}
			_ = st.Close()
			_ = deviceLn.Close()
		})
	}
	defer cleanup()

	settings, found, err := st.GetSettings()
	if err != nil {
		return fmt.Errorf("load settings: %w", err)
	}
	if !found {
		settings = config.Settings{Name: nodeName, PublicOrigin: origin, Limits: limits}
		if err := config.ValidateSettings(&settings); err != nil {
			return fmt.Errorf("fixture settings: %w", err)
		}
		if err := st.CreateSettings(&settings); err != nil {
			return fmt.Errorf("create settings: %w", err)
		}
	} else {
		settings.Name = nodeName
		settings.PublicOrigin = origin
		settings.Limits = limits
		if err := config.ValidateSettings(&settings); err != nil {
			return fmt.Errorf("fixture settings: %w", err)
		}
		if err := st.UpdateSettings(&settings); err != nil {
			return fmt.Errorf("update settings: %w", err)
		}
	}
	st.ApplyLimits(settings.Limits)
	if err := st.SeedBuiltinDefaults(); err != nil {
		return fmt.Errorf("seed built-in defaults: %w", err)
	}

	project := config.ProjectConfig{ID: "fixture", Name: "Fixture Project", Root: projectRoot, MaxWorkers: 2}
	if err := config.ValidateProject(&project, settings.Limits); err != nil {
		return fmt.Errorf("fixture project: %w", err)
	}
	if err := st.CreateProject(&project); err != nil {
		if !errors.Is(err, store.ErrExists) {
			return fmt.Errorf("create fixture project: %w", err)
		}
		existing, gerr := st.GetProject("fixture")
		if gerr != nil {
			return fmt.Errorf("load existing fixture project: %w", gerr)
		}
		if existing.Root != project.Root {
			return fmt.Errorf("project fixture in data-dir points to %q, not %q", existing.Root, project.Root)
		}
		project = existing
	}

	profiles, err := st.ListProfiles()
	if err != nil {
		return fmt.Errorf("load profiles: %w", err)
	}
	profileID := ""
	for _, p := range profiles {
		if p.ID == "task" && !p.Archived {
			profileID = p.ID
			break
		}
	}
	if profileID == "" {
		return errors.New("seeded task profile missing")
	}
	if _, err := st.GetModel(defaultModelAlias); err != nil {
		return fmt.Errorf("seeded model %q missing: %w", defaultModelAlias, err)
	}
	if _, err := st.StartEpoch(); err != nil {
		return fmt.Errorf("start event epoch: %w", err)
	}
	if _, err := st.PlanWorkerRecovery(time.Now()); err != nil {
		return fmt.Errorf("plan worker recovery: %w", err)
	}

	node = api.New(api.Runtime{
		DataDir:      dataDir,
		DeviceListen: listenAddr,
		Streamer:     fakeprovider.New(),
	}, st, settings)
	if err := node.RecoverWorkers(); err != nil {
		return fmt.Errorf("recover workers: %w", err)
	}
	httpServer = &http.Server{
		Handler:           node,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	serveErr := make(chan error, 1)
	go func() {
		serveErr <- httpServer.Serve(deviceLn)
	}()

	probeHost := listenHost
	switch probeHost {
	case "", "0.0.0.0":
		probeHost = "127.0.0.1"
	case "::":
		probeHost = "::1"
	}
	healthURL := "http://" + net.JoinHostPort(probeHost, port) + "/healthz"
	client := &http.Client{Timeout: 2 * time.Second}
	deadline := time.Now().Add(10 * time.Second)
	healthy := false
	for time.Now().Before(deadline) {
		select {
		case err := <-serveErr:
			if err == nil {
				err = errors.New("listener stopped")
			}
			return fmt.Errorf("collab-node listener failed before ready: %w", err)
		default:
		}
		resp, err := client.Get(healthURL)
		if err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				healthy = true
				break
			}
		}
		select {
		case err := <-serveErr:
			if err == nil {
				err = errors.New("listener stopped")
			}
			return fmt.Errorf("collab-node listener failed before ready: %w", err)
		case <-time.After(50 * time.Millisecond):
		}
	}
	if !healthy {
		return fmt.Errorf("collab-node did not become healthy at %s", healthURL)
	}

	pairing, err := node.CreatePairingCode()
	if err != nil {
		return fmt.Errorf("create pairing code: %w", err)
	}
	var payload struct {
		V      int    `json:"v"`
		Origin string `json:"origin"`
		Code   string `json:"code"`
		Name   string `json:"name"`
	}
	if err := json.Unmarshal([]byte(pairing.Payload), &payload); err != nil {
		return fmt.Errorf("decode pairing payload: %w", err)
	}
	if payload.V != 1 || payload.Origin != origin || payload.Code != pairing.Code || payload.Name != settings.Name ||
		strings.Contains(pairing.Payload, "spki") || strings.Contains(pairing.Payload, "https://") ||
		strings.Contains(pairing.Payload, "token") {
		return fmt.Errorf("node returned an unexpected pairing payload (origin=%q, want %q)", payload.Origin, origin)
	}

	desc := readyDescriptor{
		Origin:           origin,
		Listen:           listenAddr,
		QRPayload:        pairing.Payload,
		PairingExpiresAt: pairing.ExpiresAt.UTC().Format(time.RFC3339),
		NodeName:         settings.Name,
		ProjectID:        project.ID,
		ProjectRoot:      project.Root,
		ProfileID:        profileID,
		ModelAlias:       defaultModelAlias,
		DataDir:          dataDir,
		FakeProvider:     true,
		Note:             "Test-only fixture for the trusted LAN. Node Config is on the paired mobile app over authenticated /v1; device API and pairing QR are plaintext HTTP on the trusted LAN. Stop this process with SIGTERM/SIGINT to stop collab-node.",
	}
	rawDesc, err := json.MarshalIndent(desc, "", "  ")
	if err != nil {
		return err
	}
	if readyFile != "" {
		if err := writeFileAtomic(readyFile, append(rawDesc, '\n'), 0o600); err != nil {
			return fmt.Errorf("write ready file: %w", err)
		}
		fmt.Fprintf(os.Stderr, "ready: %s\n", readyFile)
	} else {
		line, _ := json.Marshal(desc)
		fmt.Println(string(line))
	}
	fmt.Fprintf(os.Stderr, "collab-node-fixture: origin=%s listen=%s project=%s profile=%s (Ctrl-C/SIGTERM to stop)\n", origin, listenAddr, project.ID, profileID)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	select {
	case <-sigCh:
		cleanup()
		return nil
	case err := <-serveErr:
		if err == nil || errors.Is(err, http.ErrServerClosed) {
			err = errors.New("listener stopped unexpectedly")
		}
		return fmt.Errorf("collab-node listener exited: %w", err)
	}
}

func createSampleProject(root string) error {
	if err := os.MkdirAll(filepath.Join(root, "src"), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(root, "README.md"), []byte("# Fixture Project\n\nThis project is served by collab-node-fixture.\n"), 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(root, "src", "example.txt"), []byte("hello from the fixture project\n"), 0o600); err != nil {
		return err
	}
	return nil
}

func writeFileAtomic(path string, data []byte, perm os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".collab-fixture-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	defer os.Remove(name)
	if err := tmp.Chmod(perm); err != nil {
		_ = tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(name, path)
}
