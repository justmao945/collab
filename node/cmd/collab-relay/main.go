// Command collab-relay is the content-blind public relay for Collab sealed
// channels. It bridges Android App connections to registered Node control
// sockets and never stores or interprets sealed frames.
package main

import (
	"context"
	"encoding/base64"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"collab/node/internal/relay"
)

// Version is the collab-relay binary version.
const Version = "0.1.0"

func main() { os.Exit(run(os.Args[1:], os.Stdout, os.Stderr)) }

func printUsage(w io.Writer) {
	fmt.Fprintln(w, "Usage:")
	fmt.Fprintln(w, "  collab-relay -listen ADDR -secret-file PATH")
	fmt.Fprintln(w, "  collab-relay -version")
	fmt.Fprintln(w, "  collab-relay help | -h | --help")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "Flags:")
	fmt.Fprintln(w, "  -listen ADDR         TCP listen address (default 0.0.0.0:7444)")
	fmt.Fprintln(w, "  -secret-file PATH    file containing base64 of exactly 32 relay secret bytes")
	fmt.Fprintln(w, "  -version             print version and exit")
	fmt.Fprintln(w)
	fmt.Fprintln(w, "The relay stores nothing on disk and never interprets sealed frames.")
}

func run(args []string, stdout, stderr io.Writer) int {
	if len(args) > 0 {
		switch args[0] {
		case "help", "-h", "--help":
			printUsage(stdout)
			return 0
		case "-version", "--version":
			fmt.Fprintln(stdout, "collab-relay", Version)
			return 0
		}
	}
	fs := flag.NewFlagSet("collab-relay", flag.ContinueOnError)
	fs.SetOutput(stderr)
	listen := fs.String("listen", "0.0.0.0:7444", "TCP listen address (host:port)")
	secretFile := fs.String("secret-file", "", "file containing base64 of exactly 32 secret bytes")
	version := fs.Bool("version", false, "print version and exit")
	fs.Usage = func() {
		fmt.Fprintln(fs.Output(), "Usage: collab-relay -listen ADDR -secret-file PATH")
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if *version {
		fmt.Fprintln(stdout, "collab-relay", Version)
		return 0
	}
	if fs.NArg() != 0 {
		fmt.Fprintf(stderr, "collab-relay: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		fs.Usage()
		return 2
	}
	if strings.TrimSpace(*secretFile) == "" {
		fmt.Fprintln(stderr, "collab-relay: -secret-file is required")
		fs.Usage()
		return 2
	}
	secret, err := loadRelaySecret(*secretFile)
	if err != nil {
		fmt.Fprintf(stderr, "collab-relay: %v\n", err)
		return 1
	}
	if err := serve(*listen, secret); err != nil {
		fmt.Fprintf(stderr, "collab-relay: %v\n", err)
		return 1
	}
	return 0
}

func loadRelaySecret(path string) ([]byte, error) {
	path = strings.TrimSpace(path)
	if path == "" {
		return nil, errors.New("secret file path is required")
	}
	info, err := os.Lstat(path)
	if err != nil {
		return nil, fmt.Errorf("secret file: %w", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, errors.New("secret file must be a regular file, not a symlink")
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok || int(st.Uid) != os.Geteuid() {
		return nil, errors.New("secret file must be owned by the current user")
	}
	if info.Mode().Perm()&0o077 != 0 {
		return nil, errors.New("secret file must not be accessible by group/other (chmod 600)")
	}
	if info.Size() <= 0 || info.Size() > 4096 {
		return nil, errors.New("secret file has invalid size")
	}
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_CLOEXEC|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, fmt.Errorf("open secret file: %w", err)
	}
	f := os.NewFile(uintptr(fd), path)
	raw, err := io.ReadAll(io.LimitReader(f, 4097))
	_ = f.Close()
	if err != nil {
		return nil, fmt.Errorf("read secret file: %w", err)
	}
	if len(raw) > 4096 {
		return nil, errors.New("secret file is too large")
	}
	s := strings.TrimSpace(string(raw))
	if s == "" {
		return nil, errors.New("secret file is empty")
	}
	if strings.ContainsAny(s, " \t\r\n") {
		return nil, errors.New("secret file must contain only base64 with no internal whitespace")
	}
	b, err := base64.StdEncoding.Strict().DecodeString(s)
	if err != nil {
		return nil, errors.New("secret file must contain standard base64 with padding")
	}
	if len(b) != 32 {
		return nil, errors.New("secret file must contain base64 of exactly 32 bytes")
	}
	if base64.StdEncoding.EncodeToString(b) != s {
		return nil, errors.New("secret file must contain canonical standard base64")
	}
	return b, nil
}

func serve(listen string, secret []byte) error {
	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return fmt.Errorf("listen %s: %w", listen, err)
	}
	rl, err := relay.New(relay.Config{
		Secret: secret,
		Logf: func(level, source, message string) {
			if level == "error" || level == "warning" {
				log.Printf("[%s] %s: %s", level, source, message)
			}
		},
	})
	if err != nil {
		_ = ln.Close()
		return err
	}
	server := &http.Server{
		Handler:           rl,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	serveErr := make(chan error, 1)
	go func() { serveErr <- server.Serve(ln) }()
	log.Printf("collab-relay %s listening on ws://%s (health http://%s/healthz)", Version, ln.Addr().String(), ln.Addr().String())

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
		runErr = fmt.Errorf("relay listener error: %w", err)
	}
	rl.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if err := server.Shutdown(ctx); err != nil {
		_ = server.Close()
		if runErr == nil {
			runErr = fmt.Errorf("shutdown: %w", err)
		}
	}
	_ = ln.Close()
	return runErr
}
