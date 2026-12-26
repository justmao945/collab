package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"collab/server/internal/api"
	"collab/server/internal/config"
	"collab/server/internal/model"
	"collab/server/internal/store"
	"collab/server/internal/tlsutil"
)

func main() {
	configPath := flag.String("config", "server.json", "path to the server JSON configuration file")
	showVersion := flag.Bool("version", false, "print version and exit")
	flag.Parse()

	if *showVersion {
		fmt.Println("collab-server", api.Version)
		return
	}

	cfg, err := config.Load(*configPath)
	if err != nil {
		log.Fatalf("config error: %v", err)
	}
	if err := os.MkdirAll(cfg.DataDir, 0o700); err != nil {
		log.Fatalf("dataDir: %v", err)
	}
	st, err := store.Open(cfg.DataDir, cfg.Limits.EventRetention, cfg.Limits.LogRetention, cfg.Limits.MaxProfiles, cfg.Limits.MaxDevices)
	if err != nil {
		log.Fatalf("store: %v", err)
	}
	epoch, err := st.StartEpoch()
	if err != nil {
		log.Fatalf("start event epoch: %v", err)
	}
	tlsRes, err := tlsutil.LoadOrCreate(cfg)
	if err != nil {
		log.Fatalf("tls: %v", err)
	}
	srv := api.New(cfg, st, tlsRes)

	if err := seedDefaultProfile(cfg, st, srv); err != nil {
		log.Fatalf("seed profile: %v", err)
	}
	for _, p := range cfg.Projects {
		if p.DefaultProfileID == "" {
			continue
		}
		prof, err := st.GetProfile(p.DefaultProfileID)
		if err != nil {
			log.Fatalf("project %q defaultProfileId %q does not exist; create the profile first or remove defaultProfileId", p.ID, p.DefaultProfileID)
		}
		if prof.Archived {
			log.Printf("warning: project %q defaultProfileId %q is archived", p.ID, p.DefaultProfileID)
		}
	}

	changed, err := st.ReconcileWorkers(time.Now())
	if err != nil {
		log.Fatalf("reconcile workers: %v", err)
	}
	for _, wk := range changed {
		srv.Log("warning", "worker", fmt.Sprintf("%s was active at shutdown/restart and is now interrupted", wk.ID))
	}

	srv.Log("info", "server", fmt.Sprintf("starting collab-server %s name=%q origin=%s selfSignedTLS=%v", api.Version, cfg.Name, cfg.PublicOrigin, tlsRes.Info.SelfSigned))
	srv.Log("info", "server", fmt.Sprintf("event epoch=%s", epoch))

	ln, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		log.Fatalf("listen %s: %v", cfg.Listen, err)
	}
	tlsLn := tls.NewListener(ln, config.ServerTLSConfig(tlsRes.Certificate))
	httpSrv := &http.Server{
		Handler:           srv,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}

	serveErr := make(chan error, 1)
	go func() {
		err := httpSrv.Serve(tlsLn)
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			serveErr <- err
			return
		}
		serveErr <- nil
	}()

	srv.Log("info", "server", fmt.Sprintf("listening on %s (admin: %s/)", ln.Addr().String(), cfg.PublicOrigin))
	log.Printf("collab-server %s listening on https://%s/ (public origin %s, admin mode %s)", api.Version, ln.Addr().String(), cfg.PublicOrigin, cfg.Admin.Mode)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	select {
	case sig := <-sigCh:
		log.Printf("received %s, shutting down", sig)
	case err := <-serveErr:
		if err != nil {
			log.Fatalf("server error: %v", err)
		}
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	_ = httpSrv.Shutdown(ctx)
	srv.Shutdown()
	srv.Log("info", "server", "shutdown complete")
	_ = st.Close()
	log.Printf("shutdown complete")
}

func seedDefaultProfile(cfg *config.Config, st *store.Store, srv *api.Server) error {
	profiles, err := st.ListProfiles()
	if err != nil {
		return err
	}
	if len(profiles) > 0 || len(cfg.Models) == 0 {
		return nil
	}
	m := cfg.Models[0]
	p := model.Profile{
		ID:          "general",
		Slug:        "general",
		Name:        "General",
		IntendedUse: "General worker profile (read-only by default)",
		Prompt:      "",
		ModelAlias:  m.Alias,
		Effort:      m.DefaultEffort,
		ToolPolicy:  config.ToolPolicyReadOnly,
	}
	if err := st.CreateProfile(&p); err != nil {
		return err
	}
	srv.Log("info", "server", fmt.Sprintf("seeded default profile \"general\" with model %s (read_only)", m.Alias))
	return nil
}
