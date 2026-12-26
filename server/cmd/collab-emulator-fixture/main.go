// Command collab-emulator-fixture starts the real collab-server binary with
// the deterministic fake omp for Android emulator integration tests.
//
// It listens on host loopback, publishes a plaintext HTTP publicOrigin
// reachable from the Android emulator (default http://10.0.2.2:<port>), keeps
// the loopback-only Admin UI/API on a separate HTTP port with no login,
// seeds a fixture project through the SQLite-backed Admin API, uses the seeded
// built-in task profile/model, creates one short-lived pairing code,
// and writes a JSON descriptor containing the exact QR payload. It never calls
// a real model provider and removes any temporary directories on exit.
//
// The fixture runs in the foreground until SIGINT/SIGTERM (or until the server
// exits unexpectedly). It does not leave a background server behind.
package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"
)

const defaultModelAlias = "deepseek-v4.1-flash"

type readyDescriptor struct {
	Origin           string   `json:"origin"`
	Listen           string   `json:"listen"`
	AdminOrigin      string   `json:"adminOrigin"`
	QRPayload        string   `json:"qrPayload"`
	QRPNGDataURL     string   `json:"qrPngDataUrl,omitempty"`
	PairingCode      string   `json:"pairingCode"`
	PairingExpiresAt string   `json:"pairingExpiresAt"`
	ServerName       string   `json:"serverName"`
	ProjectID        string   `json:"projectId"`
	ProjectRoot      string   `json:"projectRoot"`
	ProfileID        string   `json:"profileId"`
	ModelAlias       string   `json:"modelAlias"`
	DataDir          string   `json:"dataDir"`
	FakeOMPPath      string   `json:"fakeOmpPath"`
	ServerBinary     string   `json:"serverBinary"`
	FakeOMPBriefs    []string `json:"fakeOmpBriefs"`
	Note             string   `json:"note"`
}

type pairingView struct {
	Code         string `json:"code"`
	ExpiresAt    string `json:"expiresAt"`
	QRPayload    string `json:"qrPayload"`
	QRPNGDataURL string `json:"qrPngDataUrl"`
	Payload      struct {
		V      int    `json:"v"`
		Origin string `json:"origin"`
		Code   string `json:"code"`
		Name   string `json:"name"`
	} `json:"payload"`
}

func main() {
	readyFile := flag.String("ready-file", "", "write the JSON descriptor here (0600); if empty it is printed as one line to stdout")
	originHost := flag.String("origin-host", "10.0.2.2", "host used in publicOrigin and the pairing QR (10.0.2.2 is the Android emulator host loopback alias)")
	listenHost := flag.String("listen-host", "127.0.0.1", "host interface for collab-server to listen on (keep 127.0.0.1 for the emulator; use 0.0.0.0 for a physical device)")
	projectRoot := flag.String("project", "", "existing project root to serve (default: temporary sample project)")
	dataDir := flag.String("data-dir", "", "server dataDir (default: temporary directory)")
	serverBin := flag.String("server-bin", "", "existing collab-server binary (default: build ./cmd/collab-server)")
	fakeOMP := flag.String("fakeomp", "", "existing fake omp binary (default: build ./testdata/fakeomp)")
	serverName := flag.String("name", "emulator fixture", "server name shown in pairing/admin")
	pairingTTL := flag.Int("pairing-ttl-seconds", 900, "one-time pairing code lifetime in seconds")
	flag.Parse()

	if err := run(*readyFile, *originHost, *listenHost, *projectRoot, *dataDir, *serverBin, *fakeOMP, *serverName, *pairingTTL); err != nil {
		fmt.Fprintln(os.Stderr, "collab-emulator-fixture:", err)
		os.Exit(1)
	}
}

func run(readyFile, originHost, listenHost, projectRoot, dataDir, serverBin, fakeOMP, serverName string, pairingTTL int) error {
	if strings.TrimSpace(originHost) == "" || strings.TrimSpace(listenHost) == "" {
		return errors.New("origin-host and listen-host must be non-empty")
	}
	if pairingTTL < 10 || pairingTTL > 86400 {
		return errors.New("pairing-ttl-seconds must be between 10 and 86400")
	}
	tempRoot, err := os.MkdirTemp("", "collab-emulator-fixture-*")
	if err != nil {
		return fmt.Errorf("create temp dir: %w", err)
	}
	defer os.RemoveAll(tempRoot)

	serverDir, err := findServerDir()
	if err != nil {
		return err
	}
	if serverBin == "" {
		serverBin = filepath.Join(tempRoot, "collab-server")
		if err := goBuild(serverDir, "./cmd/collab-server", serverBin); err != nil {
			return fmt.Errorf("build collab-server: %w", err)
		}
	} else if abs, err := filepath.Abs(serverBin); err == nil {
		serverBin = abs
	}
	if fakeOMP == "" {
		fakeOMP = filepath.Join(tempRoot, "fakeomp")
		if err := goBuild(serverDir, "./testdata/fakeomp", fakeOMP); err != nil {
			return fmt.Errorf("build fakeomp: %w", err)
		}
	} else if abs, err := filepath.Abs(fakeOMP); err == nil {
		fakeOMP = abs
	}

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

	pickPort := func(host string) (int, error) {
		ln, err := net.Listen("tcp", net.JoinHostPort(host, "0"))
		if err != nil {
			return 0, fmt.Errorf("pick free port on %s: %w", host, err)
		}
		port := ln.Addr().(*net.TCPAddr).Port
		_ = ln.Close()
		return port, nil
	}
	devicePort, err := pickPort(listenHost)
	if err != nil {
		return err
	}
	adminPort, err := pickPort("127.0.0.1")
	if err != nil {
		return err
	}
	for adminPort == devicePort && strings.TrimSpace(listenHost) == "127.0.0.1" {
		adminPort, err = pickPort("127.0.0.1")
		if err != nil {
			return err
		}
	}
	listenAddr := net.JoinHostPort(listenHost, fmt.Sprintf("%d", devicePort))
	origin := "http://" + net.JoinHostPort(originHost, fmt.Sprintf("%d", devicePort))
	adminListen := net.JoinHostPort("127.0.0.1", fmt.Sprintf("%d", adminPort))
	adminOrigin := "http://" + adminListen

	var serverLog bytes.Buffer
	serverCmd := exec.Command(serverBin,
		"-dataDir", dataDir,
		"-listen", listenAddr,
		"-adminListen", adminListen,
		"-publicOrigin", origin,
	)
	serverCmd.Stdout = &serverLog
	serverCmd.Stderr = &serverLog
	serverCmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true, Pdeathsig: syscall.SIGTERM}
	if err := serverCmd.Start(); err != nil {
		return fmt.Errorf("start collab-server: %w", err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- serverCmd.Wait() }()
	serverStopped := false
	stopServer := func() {
		if serverStopped || serverCmd.Process == nil {
			return
		}
		serverStopped = true
		_ = syscall.Kill(-serverCmd.Process.Pid, syscall.SIGTERM)
		select {
		case <-waitCh:
		case <-time.After(10 * time.Second):
			_ = syscall.Kill(-serverCmd.Process.Pid, syscall.SIGKILL)
			select {
			case <-waitCh:
			case <-time.After(3 * time.Second):
			}
		}
	}
	defer stopServer()

	client := &http.Client{Timeout: 5 * time.Second}
	healthURL := adminOrigin + "/healthz"
	deadline := time.Now().Add(20 * time.Second)
	healthy := false
	for time.Now().Before(deadline) {
		select {
		case err := <-waitCh:
			serverStopped = true
			return fmt.Errorf("collab-server exited before becoming ready: %v\n%s", err, serverLog.String())
		default:
		}
		resp, err := client.Get(healthURL)
		if err == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == 200 {
				healthy = true
				break
			}
		}
		select {
		case err := <-waitCh:
			serverStopped = true
			return fmt.Errorf("collab-server exited before becoming ready: %v\n%s", err, serverLog.String())
		case <-time.After(100 * time.Millisecond):
		}
	}
	if !healthy {
		return fmt.Errorf("collab-server did not become healthy at %s\n%s", healthURL, serverLog.String())
	}

	rawSettings, err := adminJSON(client, "GET", adminOrigin+"/admin/api/settings", nil)
	if err != nil {
		return err
	}
	var currentSettings struct {
		Revision int            `json:"revision"`
		Limits   map[string]any `json:"limits"`
	}
	if err := json.Unmarshal(rawSettings, &currentSettings); err != nil {
		return fmt.Errorf("decode settings: %w", err)
	}
	currentSettings.Limits["pairingCodeTTLSeconds"] = pairingTTL
	currentSettings.Limits["startTimeoutSeconds"] = 20
	currentSettings.Limits["commandTimeoutSeconds"] = 10
	currentSettings.Limits["abortGraceSeconds"] = 5
	currentSettings.Limits["parkGraceSeconds"] = 2
	currentSettings.Limits["eventRetention"] = 200
	currentSettings.Limits["eventReplayLimit"] = 100
	if _, err := adminJSON(client, "PUT", adminOrigin+"/admin/api/settings", map[string]any{
		"serverName": serverName, "publicOrigin": origin, "ompPath": fakeOMP,
		"limits": currentSettings.Limits, "revision": currentSettings.Revision,
	}); err != nil {
		return err
	}
	if _, err := adminJSON(client, "POST", adminOrigin+"/admin/api/projects", map[string]any{
		"id": "fixture", "name": "Fixture Project", "root": projectRoot, "maxWorkers": 2,
	}); err != nil {
		return err
	}
	rawProfiles, err := adminJSON(client, "GET", adminOrigin+"/admin/api/profiles", nil)
	if err != nil {
		return err
	}
	if !strings.Contains(string(rawProfiles), `"id":"task"`) {
		return errors.New("seeded task profile missing")
	}
	profileID := "task"
	view, err := createPairing(client, adminOrigin)
	if err != nil {
		return err
	}
	if view.QRPayload == "" || view.Payload.V != 1 || view.Payload.Origin != origin ||
		strings.Contains(view.QRPayload, "spki") || strings.Contains(view.QRPayload, "https://") {
		return fmt.Errorf("server returned an unexpected pairing payload (origin=%q, want %q)", view.Payload.Origin, origin)
	}

	desc := readyDescriptor{
		Origin:           origin,
		Listen:           listenAddr,
		AdminOrigin:      adminOrigin,
		QRPayload:        view.QRPayload,
		QRPNGDataURL:     view.QRPNGDataURL,
		PairingCode:      view.Code,
		PairingExpiresAt: view.ExpiresAt,
		ServerName:       serverName,
		ProjectID:        "fixture",
		ProjectRoot:      projectRoot,
		ProfileID:        profileID,
		ModelAlias:       defaultModelAlias,
		DataDir:          dataDir,
		FakeOMPPath:      fakeOMP,
		ServerBinary:     serverBin,
		FakeOMPBriefs: []string{
			"normal brief completes with result: Result for: <brief>",
			"brief containing WAIT_STEER waits up to 8s for a native steer then completes with: done: <steer message>",
			"brief containing WAIT_ABORT waits for abort and completes cancelled",
			"brief containing FAIL completes failed with fake provider failure",
			"brief containing WRITE:<path> emits a write tool event and tracks changedPaths",
			"brief containing DEFER_SETTLE emits session_settled shortly after prompt_result",
		},
		Note: "Test-only fixture for the trusted LAN. Admin is loopback-only HTTP without login; device API and QR are plaintext HTTP on the trusted LAN. Stop this process with SIGTERM/SIGINT to stop collab-server.",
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
	fmt.Fprintf(os.Stderr, "collab-emulator-fixture: origin=%s listen=%s project=%s profile=%s (Ctrl-C/SIGTERM to stop)\n", origin, listenAddr, "fixture", profileID)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	select {
	case <-sigCh:
		stopServer()
		return nil
	case err := <-waitCh:
		serverStopped = true
		return fmt.Errorf("collab-server exited unexpectedly: %v\n%s", err, serverLog.String())
	}
}

func findServerDir() (string, error) {
	_, file, _, ok := runtime.Caller(0)
	if ok {
		dir := filepath.Dir(filepath.Dir(filepath.Dir(file)))
		if _, err := os.Stat(filepath.Join(dir, "go.mod")); err == nil {
			return dir, nil
		}
	}
	wd, err := os.Getwd()
	if err != nil {
		return "", err
	}
	dir := wd
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.mod")); err == nil {
			return dir, nil
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", errors.New("cannot locate server module directory (set -server-bin and -fakeomp explicitly)")
		}
		dir = parent
	}
}

func goBuild(dir, pkg, out string) error {
	cmd := exec.Command("go", "build", "-o", out, pkg)
	cmd.Dir = dir
	output, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("%v: %s", err, strings.TrimSpace(string(output)))
	}
	return nil
}

func createSampleProject(root string) error {
	if err := os.MkdirAll(filepath.Join(root, "src"), 0o755); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(root, "README.md"), []byte("# Fixture Project\n\nThis project is served by collab-emulator-fixture.\n"), 0o600); err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(root, "src", "example.txt"), []byte("hello from the fixture project\n"), 0o600); err != nil {
		return err
	}
	return nil
}

func adminJSON(client *http.Client, method, url string, body any) ([]byte, error) {
	var reader io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequest(method, url, reader)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Collab-Admin", "1")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("%s %s: HTTP %d: %s", method, url, resp.StatusCode, strings.TrimSpace(string(raw)))
	}
	return raw, nil
}

func createPairing(client *http.Client, adminOrigin string) (pairingView, error) {
	raw, err := adminJSON(client, "POST", adminOrigin+"/admin/api/pairing", nil)
	if err != nil {
		return pairingView{}, err
	}
	var view pairingView
	if err := json.Unmarshal(raw, &view); err != nil {
		return pairingView{}, fmt.Errorf("decode pairing view: %w", err)
	}
	return view, nil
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
