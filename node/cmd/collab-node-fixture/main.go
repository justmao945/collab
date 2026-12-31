// Command collab-node-fixture runs an in-process file-only Agent Node with a
// deterministic fake provider for Android integration tests. It never calls a
// real provider and removes temporary directories on exit.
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
	"collab/node/internal/channel"
	"collab/node/internal/config"
	"collab/node/internal/fakeprovider"
	"collab/node/internal/idgen"
	"collab/node/internal/store"
)

const defaultModelAlias = "deepseek-v4.1-flash"

type readyDescriptor struct {
	Endpoints        []store.PairingEndpoint `json:"endpoints"`
	Listen           string                  `json:"listen"`
	QRPayload        string                  `json:"qrPayload"`
	PairingExpiresAt string                  `json:"pairingExpiresAt"`
	NodeID           string                  `json:"nodeId"`
	NodeName         string                  `json:"nodeName"`
	ProjectID        string                  `json:"projectId"`
	ProjectRoot      string                  `json:"projectRoot"`
	ProfileID        string                  `json:"profileId"`
	ModelAlias       string                  `json:"modelAlias"`
	DataDir          string                  `json:"dataDir"`
	FakeProvider     bool                    `json:"fakeProvider"`
	Note             string                  `json:"note"`
}

func main() {
	readyFile := flag.String("ready-file", "", "write the JSON descriptor here (0600); if empty print one line")
	listenHost := flag.String("listen-host", "127.0.0.1", "host interface to listen on and advertise in the pairing QR")
	projectRoot := flag.String("project", "", "existing project root (default temporary sample project)")
	dataDir := flag.String("data-dir", "", "dataDir (default temporary directory)")
	nodeName := flag.String("name", "emulator fixture", "node name shown in pairing")
	flag.Parse()
	if err := run(*readyFile, *listenHost, *projectRoot, *dataDir, *nodeName); err != nil {
		fmt.Fprintln(os.Stderr, "collab-node-fixture:", err)
		os.Exit(1)
	}
}

func run(readyFile, listenHost, projectRoot, dataDir, nodeName string) error {
	if strings.TrimSpace(listenHost) == "" {
		return errors.New("listen-host must be non-empty")
	}
	if strings.TrimSpace(nodeName) == "" {
		return errors.New("name must be non-empty")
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
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return err
	}
	canonicalRoot, err := config.CanonicalPath(projectRoot)
	if err != nil {
		return fmt.Errorf("project root: %w", err)
	}
	cfg := config.NodeConfig{
		Version:  config.NodeConfigVersion,
		NodeID:   idgen.UUID(),
		NodeName: nodeName,
		Listen:   listenAddr,
		Projects: []config.ProjectConfig{{ID: "fixture", Root: canonicalRoot}},
		ProviderKeys: map[string]string{
			"opencode-go": "fake-fixture-key-opencode", "kimi-code": "fake-fixture-key-kimi",
		},
	}
	if err := config.ValidateNodeConfig(&cfg, dataDir); err != nil {
		return err
	}
	rawCfg, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	if err := writeFileAtomic(filepath.Join(dataDir, "config.json"), append(rawCfg, '\n'), 0o600); err != nil {
		return err
	}
	st, err := store.Open(dataDir)
	if err != nil {
		return fmt.Errorf("open store: %w", err)
	}
	var node *api.Node
	var httpServer *http.Server
	var cancelChannel context.CancelFunc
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
			if cancelChannel != nil {
				cancelChannel()
			}
			if node != nil {
				node.Shutdown()
			}
			_ = st.Close()
			_ = deviceLn.Close()
		})
	}
	defer cleanup()
	if _, err := st.PlanWorkerRecovery(time.Now()); err != nil {
		return fmt.Errorf("plan worker recovery: %w", err)
	}
	settings := config.Settings{Name: st.NodeName(), Limits: config.DefaultLimits(), Agents: cfg.Agents, Omp: cfg.Omp}
	node = api.New(api.Runtime{DataDir: dataDir, DeviceListen: listenAddr, Streamer: fakeprovider.New()}, st, settings)
	if err := node.RecoverWorkers(); err != nil {
		return fmt.Errorf("recover workers: %w", err)
	}
	channelKey, err := st.ChannelKey()
	if err != nil {
		return fmt.Errorf("channel key: %w", err)
	}
	channelServer := &channel.Server{
		Key: channelKey, NodeID: st.NodeID(), NodeName: st.NodeName(), Version: api.Version,
		Host: listenAddr, Handler: node,
	}
	channelCtx, cancelChannelFn := context.WithCancel(context.Background())
	cancelChannel = cancelChannelFn
	httpServer = &http.Server{
		Handler:           channel.NewHTTPHandler(channelCtx, channelServer, api.Version),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	serveErr := make(chan error, 1)
	go func() { serveErr <- httpServer.Serve(deviceLn) }()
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
			return fmt.Errorf("listener failed before ready: %w", err)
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
			return fmt.Errorf("listener failed before ready: %w", err)
		case <-time.After(50 * time.Millisecond):
		}
	}
	if !healthy {
		return fmt.Errorf("node did not become healthy at %s", healthURL)
	}
	pairing, err := store.GeneratePairing(dataDir)
	if err != nil {
		return fmt.Errorf("create pairing code: %w", err)
	}
	var payload struct {
		V         int                     `json:"v"`
		NodeID    string                  `json:"nodeId"`
		Name      string                  `json:"name"`
		Key       string                  `json:"key"`
		Endpoints []store.PairingEndpoint `json:"endpoints"`
		Code      string                  `json:"code"`
	}
	if err := json.Unmarshal([]byte(pairing.Payload), &payload); err != nil {
		return fmt.Errorf("decode pairing payload: %w", err)
	}
	wsEndpoint := "ws://" + net.JoinHostPort(listenHost, port)
	if payload.V != 2 || payload.NodeID != cfg.NodeID || payload.Name != nodeName || payload.Code != pairing.Code || payload.Key == "" ||
		len(payload.Endpoints) != 1 || payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != wsEndpoint {
		return fmt.Errorf("unexpected pairing payload v=%d endpoints=%+v", payload.V, payload.Endpoints)
	}
	desc := readyDescriptor{
		Endpoints: payload.Endpoints, Listen: listenAddr, QRPayload: pairing.Payload,
		PairingExpiresAt: pairing.ExpiresAt.UTC().Format(time.RFC3339),
		NodeID:           cfg.NodeID, NodeName: nodeName, ProjectID: "fixture", ProjectRoot: canonicalRoot,
		ProfileID: "good", ModelAlias: defaultModelAlias, DataDir: dataDir, FakeProvider: true,
		Note: "Test-only fixture for the trusted LAN; state is file-only and removed on exit.",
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
	fmt.Fprintf(os.Stderr, "collab-node-fixture: listen=%s endpoint=%s project=%s profile=good\n", listenAddr, wsEndpoint, "fixture")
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
		return fmt.Errorf("listener exited: %w", err)
	}
}

func createSampleProject(root string) error {
	if err := os.MkdirAll(filepath.Join(root, "src"), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(root, "README.md"), []byte("# Fixture Project\n\nThis project is served by collab-node-fixture.\n"), 0o600); err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(root, "src", "example.txt"), []byte("hello from the fixture project\n"), 0o600)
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
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(name, path)
}
