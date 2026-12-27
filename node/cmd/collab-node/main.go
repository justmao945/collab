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
	"collab/node/internal/store"
)

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }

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
	fmt.Fprintln(w, "  collab-node serve [-dataDir DIR]")
	fmt.Fprintln(w, "  collab-node qr [-dataDir DIR]")
	fmt.Fprintln(w, "  collab-node -version")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "Commands:")
	fmt.Fprintln(w, "  serve   run the Agent Node foreground service")
	fmt.Fprintln(w, "  qr      write a fresh one-time pairing code and print its QR")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "Node configuration lives in <dataDir>/config.json and is edited offline.")
	fmt.Fprintln(w, "The LAN HTTP API is served only by `serve`.")
}

func runServe(args []string, stderr io.Writer) int {
	fs := flag.NewFlagSet("serve", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("dataDir", config.DefaultDataDir(), "persistent data directory (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
	fs.Usage = func() {
		fmt.Fprintln(fs.Output(), "Usage: collab-node serve [-dataDir DIR]")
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
	if err := serve(*dataDir); err != nil {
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
	abs, err := filepath.Abs(raw)
	if err != nil {
		return "", fmt.Errorf("dataDir: %w", err)
	}
	return filepath.Clean(abs), nil
}

// Test seams keep serve's real startup/shutdown ordering testable without
// opening real network listeners or calling live providers.
var (
	listenTCP     = net.Listen
	serveStreamer = buildStreamer
)

func serve(dataDirFlag string) error {
	dataDir, err := resolveDataDir(dataDirFlag)
	if err != nil {
		return err
	}
	st, err := store.Open(dataDir)
	if err != nil {
		return err
	}
	closed := false
	defer func() {
		if !closed {
			_ = st.Close()
		}
	}()
	changed, err := st.PlanWorkerRecovery(time.Now())
	if err != nil {
		return fmt.Errorf("plan worker recovery: %w", err)
	}
	settings := config.Settings{Name: st.NodeName(), Limits: config.DefaultLimits()}
	node := api.New(api.Runtime{DataDir: st.CanonicalDataDir(), DeviceListen: st.Listen(), Streamer: serveStreamer()}, st, settings)
	nodeShutdown := false
	defer func() {
		if !nodeShutdown {
			node.Shutdown()
		}
	}()
	for _, wk := range changed {
		switch wk.Status {
		case "interrupted":
			node.Log("warning", "worker", fmt.Sprintf("%s was interrupted during recovery", wk.ID))
		case "running":
			node.Log("info", "worker", fmt.Sprintf("%s will resume after restart", wk.ID))
		}
	}
	if err := node.RecoverWorkers(); err != nil {
		return fmt.Errorf("recover workers: %w", err)
	}
	node.Log("info", "node", fmt.Sprintf("starting collab-node %s name=%q", api.Version, settings.Name))
	listen := st.Listen()
	deviceLn, err := listenTCP("tcp", listen)
	if err != nil {
		return fmt.Errorf("device listen %s: %w", listen, err)
	}
	defer func() { _ = deviceLn.Close() }()
	deviceHTTP := newHTTPServer(node)
	serveErr := make(chan error, 1)
	go func() { serveErr <- deviceHTTP.Serve(deviceLn) }()
	node.Log("info", "node", fmt.Sprintf("device API listening on http://%s/", deviceLn.Addr().String()))
	log.Printf("collab-node %s device API http://%s/", api.Version, deviceLn.Addr().String())
	log.Printf("run `collab-node qr -dataDir %s` to print a fresh pairing QR", dataDir)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	defer signal.Stop(sigCh)
	var runErr error
	select {
	case sig := <-sigCh:
		log.Printf("received %s, shutting down", sig)
	case err := <-serveErr:
		if err == nil || errors.Is(err, http.ErrServerClosed) {
			err = errors.New("listener stopped unexpectedly")
		}
		runErr = fmt.Errorf("device http listener error: %w", err)
		node.Log("error", "node", runErr.Error())
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if err := deviceHTTP.Shutdown(ctx); err != nil {
		_ = deviceHTTP.Close()
		if runErr == nil {
			runErr = fmt.Errorf("shutdown: %w", err)
		}
		node.Log("error", "node", fmt.Sprintf("shutdown: %v", err))
	}
	node.Shutdown()
	nodeShutdown = true
	node.Log("info", "node", "shutdown complete")
	if err := st.Close(); err != nil {
		if runErr == nil {
			runErr = fmt.Errorf("close store: %w", err)
		}
	}
	closed = true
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
