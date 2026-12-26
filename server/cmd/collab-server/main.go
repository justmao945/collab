package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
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

	"collab/server/internal/api"
	"collab/server/internal/config"
	"collab/server/internal/store"
)

func main() {
	dataDir := config.DefaultDataDir()
	flag.StringVar(&dataDir, "dataDir", dataDir, "persistent data directory (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
	flag.StringVar(&dataDir, "data-dir", dataDir, "alias for -dataDir")
	listen := config.DefaultDeviceListen
	flag.StringVar(&listen, "listen", listen, "device API HTTP listen address")
	flag.StringVar(&listen, "deviceListen", listen, "alias for -listen")
	flag.StringVar(&listen, "device-listen", listen, "alias for -listen")
	adminListen := config.DefaultAdminListen
	flag.StringVar(&adminListen, "adminListen", adminListen, "loopback-only plaintext Admin HTTP listen address")
	flag.StringVar(&adminListen, "admin-listen", adminListen, "alias for -adminListen")
	publicOrigin := ""
	flag.StringVar(&publicOrigin, "publicOrigin", "", "bootstrap public HTTP origin (default auto-derived from LAN IP and listen port)")
	flag.StringVar(&publicOrigin, "public-origin", "", "alias for -publicOrigin")
	showVersion := flag.Bool("version", false, "print version and exit")
	flag.Parse()

	if *showVersion {
		fmt.Println("collab-server", api.Version)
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
	adminListen = strings.TrimSpace(adminListen)
	if err := config.ValidateDeviceListen(listen); err != nil {
		log.Fatalf("device listen: %v", err)
	}
	if err := config.ValidateAdminListen(adminListen); err != nil {
		log.Fatalf("admin listen: %v", err)
	}
	if config.ListenAddressConflict(listen, adminListen) {
		log.Fatalf("adminListen %q conflicts with listen %q", adminListen, listen)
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
			Name:     config.DefaultServerName(),
			OMPPath:  config.DefaultOMPPath,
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

	srv := api.New(api.Runtime{
		DataDir:      dataDir,
		DeviceListen: listen,
		AdminListen:  adminListen,
	}, st, settings)

	for _, wk := range changed {
		srv.Log("warning", "worker", fmt.Sprintf("%s was active at shutdown/restart and is now interrupted", wk.ID))
	}
	srv.Log("info", "server", fmt.Sprintf("starting collab-server %s name=%q origin=%s", api.Version, settings.Name, settings.PublicOrigin))
	srv.Log("info", "server", fmt.Sprintf("event epoch=%s", epoch))

	deviceLn, err := net.Listen("tcp", listen)
	if err != nil {
		log.Fatalf("device listen %s: %v", listen, err)
	}
	adminLn, err := net.Listen("tcp", adminListen)
	if err != nil {
		_ = deviceLn.Close()
		log.Fatalf("admin listen %s: %v", adminListen, err)
	}
	if tcpAddr, ok := adminLn.Addr().(*net.TCPAddr); !ok || tcpAddr.IP == nil || !tcpAddr.IP.IsLoopback() {
		_ = deviceLn.Close()
		_ = adminLn.Close()
		log.Fatalf("admin listen %s resolved to a non-loopback address %s", adminListen, adminLn.Addr())
	}

	deviceHTTPSrv := newHTTPServer(srv)
	adminHTTPSrv := newHTTPServer(srv.AdminHandler())
	servers := []namedServer{
		{name: "device http", srv: deviceHTTPSrv},
		{name: "admin http", srv: adminHTTPSrv},
	}

	type serveResult struct {
		name string
		err  error
	}
	serveErr := make(chan serveResult, len(servers))
	var serveWG sync.WaitGroup
	serveWG.Add(2)
	go func() {
		defer serveWG.Done()
		serveErr <- serveResult{name: "device http", err: deviceHTTPSrv.Serve(deviceLn)}
	}()
	go func() {
		defer serveWG.Done()
		serveErr <- serveResult{name: "admin http", err: adminHTTPSrv.Serve(adminLn)}
	}()

	srv.Log("info", "server", fmt.Sprintf("device API listening on http://%s/ (public origin %s, /v1)", deviceLn.Addr().String(), settings.PublicOrigin))
	srv.Log("info", "server", fmt.Sprintf("admin listening on http://%s/ (loopback only, no login)", adminLn.Addr().String()))
	log.Printf("collab-server %s device API http://%s/ (public origin %s), admin http://%s/ (loopback only)", api.Version, deviceLn.Addr().String(), settings.PublicOrigin, adminLn.Addr().String())

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	var runErr error
	select {
	case sig := <-sigCh:
		log.Printf("received %s, shutting down", sig)
	case res := <-serveErr:
		if res.err == nil || errors.Is(res.err, http.ErrServerClosed) {
			res.err = errors.New("listener stopped unexpectedly")
		}
		runErr = fmt.Errorf("%s listener error: %w", res.name, res.err)
		srv.Log("error", "server", runErr.Error())
		log.Printf("error: %v", runErr)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if err := shutdownHTTPServers(ctx, servers...); err != nil {
		if runErr == nil {
			runErr = err
		}
		srv.Log("error", "server", fmt.Sprintf("shutdown: %v", err))
		log.Printf("shutdown error: %v", err)
	}
	serveWG.Wait()
	srv.Shutdown()
	srv.Log("info", "server", "shutdown complete")
	if err := st.Close(); err != nil {
		if runErr == nil {
			runErr = fmt.Errorf("close store: %w", err)
		}
		log.Printf("store close error: %v", err)
	}
	log.Printf("shutdown complete")
	if runErr != nil {
		log.Printf("server failed: %v", runErr)
		os.Exit(1)
	}
}

type namedServer struct {
	name string
	srv  *http.Server
}

func newHTTPServer(handler http.Handler) *http.Server {
	return &http.Server{
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
}

func shutdownHTTPServers(ctx context.Context, servers ...namedServer) error {
	var wg sync.WaitGroup
	errCh := make(chan error, len(servers))
	for _, ns := range servers {
		wg.Add(1)
		go func(ns namedServer) {
			defer wg.Done()
			if err := ns.srv.Shutdown(ctx); err != nil {
				_ = ns.srv.Close()
				errCh <- fmt.Errorf("%s shutdown: %w", ns.name, err)
			}
		}(ns)
	}
	wg.Wait()
	close(errCh)
	var errs []error
	for err := range errCh {
		errs = append(errs, err)
	}
	return errors.Join(errs...)
}
