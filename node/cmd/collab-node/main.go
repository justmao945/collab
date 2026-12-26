package main

import (
	"bufio"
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
	"sync"
	"syscall"
	"time"

	"github.com/mattn/go-isatty"

	"collab/node/internal/api"
	"collab/node/internal/config"
	"collab/node/internal/store"
)

func main() {
	dataDir := config.DefaultDataDir()
	flag.StringVar(&dataDir, "dataDir", dataDir, "persistent data directory (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
	listen := config.DefaultDeviceListen
	flag.StringVar(&listen, "listen", listen, "LAN device API HTTP listen address")
	publicOrigin := ""
	flag.StringVar(&publicOrigin, "publicOrigin", "", "bootstrap public HTTP origin (default auto-derived from LAN IP and listen port)")
	showVersion := flag.Bool("version", false, "print version and exit")
	flag.Parse()

	if *showVersion {
		fmt.Println("collab-node", api.Version)
		return
	}

	dataDir = strings.TrimSpace(dataDir)
	if dataDir == "" {
		log.Fatal("dataDir is required (could not determine a default user data directory)")
	}
	absDataDir, err := filepath.Abs(dataDir)
	if err != nil {
		log.Fatalf("dataDir: %v", err)
	}
	dataDir = filepath.Clean(absDataDir)
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		log.Fatalf("dataDir: %v", err)
	}

	listen = strings.TrimSpace(listen)
	if err := config.ValidateDeviceListen(listen); err != nil {
		log.Fatalf("device listen: %v", err)
	}
	var bootstrapOrigin string
	if strings.TrimSpace(publicOrigin) != "" {
		normalized, err := config.NormalizePublicOrigin(publicOrigin)
		if err != nil {
			log.Fatalf("publicOrigin: %v", err)
		}
		bootstrapOrigin = normalized
	}

	defaults := config.DefaultLimits()
	st, err := store.Open(dataDir, defaults.EventRetention, defaults.LogRetention, defaults.MaxProfiles, defaults.MaxDevices)
	if err != nil {
		log.Fatalf("store: %v", err)
	}

	settings, found, err := st.GetSettings()
	if err != nil {
		log.Fatalf("load settings: %v", err)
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
				log.Fatalf("derive publicOrigin: %v", derr)
			}
			initial.PublicOrigin = origin
		}
		if err := config.ValidateSettings(&initial); err != nil {
			log.Fatalf("initial settings: %v", err)
		}
		if err := st.CreateSettings(&initial); err != nil {
			if errors.Is(err, store.ErrExists) {
				initial, found, err = st.GetSettings()
				if err != nil || !found {
					log.Fatalf("load settings: %v", err)
				}
			} else {
				log.Fatalf("create settings: %v", err)
			}
		}
		settings = initial
	} else {
		if err := config.ValidateSettings(&settings); err != nil {
			log.Fatalf("stored settings: %v", err)
		}
		if bootstrapOrigin != "" && bootstrapOrigin != settings.PublicOrigin {
			log.Printf("note: -publicOrigin %s ignored; using SQLite publicOrigin %s", bootstrapOrigin, settings.PublicOrigin)
		}
	}
	st.ApplyLimits(settings.Limits)
	if err := st.SeedBuiltinDefaults(); err != nil {
		log.Fatalf("seed built-in defaults: %v", err)
	}

	epoch, err := st.StartEpoch()
	if err != nil {
		log.Fatalf("start event epoch: %v", err)
	}
	changed, err := st.ReconcileWorkers(time.Now())
	if err != nil {
		log.Fatalf("reconcile workers: %v", err)
	}

	node := api.New(api.Runtime{
		DataDir:      dataDir,
		DeviceListen: listen,
		Streamer:     buildStreamer(),
	}, st, settings)

	for _, wk := range changed {
		node.Log("warning", "worker", fmt.Sprintf("%s was active at shutdown/restart and is now interrupted", wk.ID))
	}
	node.Log("info", "node", fmt.Sprintf("starting collab-node %s name=%q origin=%s", api.Version, settings.Name, settings.PublicOrigin))
	node.Log("info", "node", fmt.Sprintf("event epoch=%s", epoch))

	deviceLn, err := net.Listen("tcp", listen)
	if err != nil {
		log.Fatalf("device listen %s: %v", listen, err)
	}
	deviceHTTP := newHTTPServer(node)
	serveErr := make(chan error, 1)
	go func() {
		serveErr <- deviceHTTP.Serve(deviceLn)
	}()

	node.Log("info", "node", fmt.Sprintf("device API listening on http://%s/ (public origin %s, /v1)", deviceLn.Addr().String(), settings.PublicOrigin))
	log.Printf("collab-node %s device API http://%s/ (public origin %s)", api.Version, deviceLn.Addr().String(), settings.PublicOrigin)

	interactive := isTerminal(os.Stdin)
	printer := &pairingPrinter{out: os.Stdout, node: node, interactive: interactive}
	if err := printer.printFresh(); err != nil {
		log.Fatalf("pairing QR: %v", err)
	}
	if interactive {
		go readPairingEntries(printer, os.Stdin)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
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
		log.Printf("error: %v", runErr)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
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
	log.Printf("shutdown complete")
	if runErr != nil {
		log.Printf("node failed: %v", runErr)
		os.Exit(1)
	}
}

type pairingPrinter struct {
	mu          sync.Mutex
	out         io.Writer
	node        *api.Node
	interactive bool
}

func (p *pairingPrinter) printFresh() error {
	pairing, err := p.node.CreatePairingCode()
	if err != nil {
		return err
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	printPairingOutput(p.out, pairing, p.interactive)
	return nil
}

func printPairingOutput(out io.Writer, pairing api.TerminalPairing, interactive bool) {
	expiresIn := time.Until(pairing.ExpiresAt).Round(time.Second)
	if expiresIn < 0 {
		expiresIn = 0
	}
	_, _ = fmt.Fprintln(out)
	_, _ = fmt.Fprintln(out, "Scan this QR with the Collab Android app on the same LAN.")
	_, _ = fmt.Fprintf(out, "Pairing QR expires %s (in %s).\n\n", pairing.ExpiresAt.Local().Format("2006-01-02 15:04:05 MST"), expiresIn)
	_, _ = fmt.Fprint(out, pairing.QR)
	if !strings.HasSuffix(pairing.QR, "\n") {
		_, _ = fmt.Fprintln(out)
	}
	if interactive {
		_, _ = fmt.Fprintln(out, "Press Enter to print a fresh pairing QR without restarting workers.")
	}
	_, _ = fmt.Fprintln(out)
}

func readPairingEntries(printer *pairingPrinter, in io.Reader) {
	scanner := bufio.NewScanner(in)
	for scanner.Scan() {
		if err := printer.printFresh(); err != nil {
			_, _ = fmt.Fprintf(os.Stderr, "pairing QR: %v\n", err)
		}
	}
}

func isTerminal(f *os.File) bool {
	fd := f.Fd()
	return isatty.IsTerminal(fd) || isatty.IsCygwinTerminal(fd)
}

func newHTTPServer(handler http.Handler) *http.Server {
	return &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
}
