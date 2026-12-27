package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"collab/node/internal/api"
	"collab/node/internal/config"
	"collab/node/internal/control"
	"collab/node/internal/store"
)

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(stderr, "collab-node: a command is required")
		fmt.Fprintln(stderr)
		printUsage(stderr)
		return 2
	}
	switch args[0] {
	case "help", "-h", "--help":
		printUsage(stdout)
		return 0
	case "-version", "--version":
		fmt.Fprintln(stdout, "collab-node", api.Version)
		return 0
	case "serve":
		return runServe(args[1:], stderr)
	case "qr":
		return runQR(args[1:], stdout, stderr)
	default:
		fmt.Fprintf(stderr, "collab-node: unknown command %q\n\n", args[0])
		printUsage(stderr)
		return 2
	}
}

func printUsage(w io.Writer) {
	fmt.Fprintln(w, "Usage:")
	fmt.Fprintln(w, "  collab-node serve [-dataDir DIR] [-listen HOST:PORT] [-publicOrigin URL]")
	fmt.Fprintln(w, "  collab-node qr [-dataDir DIR]")
	fmt.Fprintln(w, "  collab-node -version")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "Commands:")
	fmt.Fprintln(w, "  serve   run the Agent Node foreground service inside this process")
	fmt.Fprintln(w, "  qr      request and print a fresh pairing QR from a running Node")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "The LAN device API is served only by `serve`. `qr` uses the local control")
	fmt.Fprintln(w, "socket <dataDir>/control.sock; it exits after printing and never stops or")
	fmt.Fprintln(w, "restarts the Node or its Workers.")
}

func runServe(args []string, stderr io.Writer) int {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("dataDir", config.DefaultDataDir(), "persistent data directory (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
	listen := fs.String("listen", config.DefaultDeviceListen, "LAN device API HTTP listen address")
	publicOrigin := fs.String("publicOrigin", "", "bootstrap public HTTP origin (default auto-derived from LAN IP and listen port)")
	fs.Usage = func() {
		fmt.Fprintln(fs.Output(), "Usage: collab-node serve [-dataDir DIR] [-listen HOST:PORT] [-publicOrigin URL]")
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if fs.NArg() != 0 {
		fmt.Fprintf(stderr, "collab-node serve: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		fs.Usage()
		return 2
	}
	if err := serve(*dataDir, *listen, *publicOrigin); err != nil {
		fmt.Fprintf(stderr, "collab-node serve: %v\n", err)
		return 1
	}
	return 0
}

func resolveDataDir(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "", errors.New("dataDir is required (could not determine a default user data directory)")
	}
	absDataDir, err := filepath.Abs(raw)
	if err != nil {
		return "", fmt.Errorf("dataDir: %w", err)
	}
	return filepath.Clean(absDataDir), nil
}

func serve(dataDirFlag, listenFlag, publicOriginFlag string) error {
	dataDir, err := resolveDataDir(dataDirFlag)
	if err != nil {
		return err
	}
	listen := strings.TrimSpace(listenFlag)
	if err := config.ValidateDeviceListen(listen); err != nil {
		return fmt.Errorf("device listen: %w", err)
	}
	var bootstrapOrigin string
	if strings.TrimSpace(publicOriginFlag) != "" {
		normalized, err := config.NormalizePublicOrigin(publicOriginFlag)
		if err != nil {
			return fmt.Errorf("publicOrigin: %w", err)
		}
		bootstrapOrigin = normalized
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("dataDir: %w", err)
	}
	if err := os.Chmod(dataDir, 0o700); err != nil {
		return fmt.Errorf("dataDir permissions: %w", err)
	}

	// Bind the private control socket before opening/mutating SQLite so a
	// second Node cannot hijack a live socket or modify a live Node's database.
	var node *api.Node
	localSrv, err := control.Listen(dataDir, func() (control.Pairing, error) {
		pairing, err := node.CreatePairingCode()
		if err != nil {
			return control.Pairing{}, err
		}
		return control.Pairing{
			Code:      pairing.Code,
			ExpiresAt: pairing.ExpiresAt,
			Payload:   pairing.Payload,
			QR:        pairing.QR,
		}, nil
	})
	if err != nil {
		return fmt.Errorf("local control: %w", err)
	}
	defer func() { _ = localSrv.Close() }()

	defaults := config.DefaultLimits()
	st, err := store.Open(dataDir, defaults.EventRetention, defaults.LogRetention, defaults.MaxProfiles, defaults.MaxDevices)
	if err != nil {
		return fmt.Errorf("store: %w", err)
	}
	storeClosed := false
	defer func() {
		if !storeClosed {
			_ = st.Close()
		}
	}()

	settings, found, err := st.GetSettings()
	if err != nil {
		return fmt.Errorf("load settings: %w", err)
	}
	if !found {
		initial := config.Settings{
			Name:     config.DefaultNodeName(),
			Limits:   config.DefaultLimits(),
			Revision: 0,
		}
		if bootstrapOrigin != "" {
			initial.PublicOrigin = bootstrapOrigin
		} else {
			origin, derr := config.DerivePublicOrigin(listen)
			if derr != nil {
				return fmt.Errorf("derive publicOrigin: %w", derr)
			}
			initial.PublicOrigin = origin
		}
		if err := config.ValidateSettings(&initial); err != nil {
			return fmt.Errorf("initial settings: %w", err)
		}
		if err := st.CreateSettings(&initial); err != nil {
			if errors.Is(err, store.ErrExists) {
				initial, found, err = st.GetSettings()
				if err != nil || !found {
					return fmt.Errorf("load settings: %w", err)
				}
			} else {
				return fmt.Errorf("create settings: %w", err)
			}
		}
		settings = initial
	} else {
		if err := config.ValidateSettings(&settings); err != nil {
			return fmt.Errorf("stored settings: %w", err)
		}
		if bootstrapOrigin != "" && bootstrapOrigin != settings.PublicOrigin {
			log.Printf("note: -publicOrigin %s ignored; using SQLite publicOrigin %s", bootstrapOrigin, settings.PublicOrigin)
		}
	}
	st.ApplyLimits(settings.Limits)
	if err := st.SeedBuiltinDefaults(); err != nil {
		return fmt.Errorf("seed built-in defaults: %w", err)
	}

	epoch, err := st.StartEpoch()
	if err != nil {
		return fmt.Errorf("start event epoch: %w", err)
	}
	changed, err := st.PlanWorkerRecovery(time.Now())
	if err != nil {
		return fmt.Errorf("plan worker recovery: %w", err)
	}

	node = api.New(api.Runtime{
		DataDir:      dataDir,
		DeviceListen: listen,
		Streamer:     buildStreamer(),
	}, st, settings)

	for _, wk := range changed {
		switch wk.Status {
		case "interrupted":
			node.Log("warning", "worker", fmt.Sprintf("%s was interrupted during recovery: %s", wk.ID, wk.Error))
		case "running":
			node.Log("info", "worker", fmt.Sprintf("%s will resume after restart", wk.ID))
		}
	}
	if err := node.RecoverWorkers(); err != nil {
		return fmt.Errorf("recover workers: %w", err)
	}
	node.Log("info", "node", fmt.Sprintf("starting collab-node %s name=%q origin=%s", api.Version, settings.Name, settings.PublicOrigin))
	node.Log("info", "node", fmt.Sprintf("event epoch=%s", epoch))

	deviceLn, err := net.Listen("tcp", listen)
	if err != nil {
		return fmt.Errorf("device listen %s: %w", listen, err)
	}
	defer func() { _ = deviceLn.Close() }()
	deviceHTTP := newHTTPServer(node)
	deviceServeErr := make(chan error, 1)
	go func() {
		deviceServeErr <- deviceHTTP.Serve(deviceLn)
	}()
	localServeErr := make(chan error, 1)
	go func() {
		localServeErr <- localSrv.Serve()
	}()

	node.Log("info", "node", fmt.Sprintf("device API listening on http://%s/ (public origin %s, /v1)", deviceLn.Addr().String(), settings.PublicOrigin))
	node.Log("info", "node", fmt.Sprintf("local control listening on unix:%s (pairing only)", localSrv.Path()))
	log.Printf("collab-node %s device API http://%s/ (public origin %s, local control unix:%s)", api.Version, deviceLn.Addr().String(), settings.PublicOrigin, localSrv.Path())
	log.Printf("run `collab-node qr` to print a fresh pairing QR (run `collab-node serve` directly in systemd; no QR is printed on startup)")

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)

	var runErr error
	select {
	case sig := <-sigCh:
		log.Printf("received %s, shutting down", sig)
	case err := <-deviceServeErr:
		if err == nil || errors.Is(err, http.ErrServerClosed) {
			err = errors.New("listener stopped unexpectedly")
		}
		runErr = fmt.Errorf("device http listener error: %w", err)
		node.Log("error", "node", runErr.Error())
		log.Printf("error: %v", runErr)
	case err := <-localServeErr:
		if err == nil || errors.Is(err, http.ErrServerClosed) {
			err = errors.New("listener stopped unexpectedly")
		}
		runErr = fmt.Errorf("local control listener error: %w", err)
		node.Log("error", "node", runErr.Error())
		log.Printf("error: %v", runErr)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if err := localSrv.Shutdown(ctx); err != nil {
		_ = localSrv.Close()
		if runErr == nil {
			runErr = fmt.Errorf("local control shutdown: %w", err)
		}
		node.Log("error", "node", fmt.Sprintf("local control shutdown: %v", err))
		log.Printf("local control shutdown error: %v", err)
	}
	if err := deviceHTTP.Shutdown(ctx); err != nil {
		_ = deviceHTTP.Close()
		if runErr == nil {
			runErr = fmt.Errorf("device http shutdown: %w", err)
		}
		node.Log("error", "node", fmt.Sprintf("shutdown: %v", err))
		log.Printf("shutdown error: %v", err)
	}
	node.Shutdown()
	node.Log("info", "node", "shutdown complete")
	if err := st.Close(); err != nil {
		if runErr == nil {
			runErr = fmt.Errorf("close store: %w", err)
		}
		log.Printf("store close error: %v", err)
	}
	storeClosed = true
	log.Printf("shutdown complete")
	return runErr
}

func newHTTPServer(handler http.Handler) *http.Server {
	return &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
}
