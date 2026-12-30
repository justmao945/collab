package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"strings"
	"time"

	"collab/node/internal/config"
	"collab/node/internal/store"
)

func runQR(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("qr", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("dataDir", config.DefaultDataDir(), "data directory containing config.json (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
	fs.Usage = func() {
		fmt.Fprintln(fs.Output(), "Usage: collab-node qr [-dataDir DIR]")
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return 0
		}
		return 2
	}
	if fs.NArg() != 0 {
		fmt.Fprintf(stderr, "collab-node qr: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		fs.Usage()
		return 2
	}
	dir, err := resolveDataDir(*dataDir)
	if err != nil {
		fmt.Fprintf(stderr, "collab-node qr: %v\n", err)
		return 1
	}
	pairing, err := store.GeneratePairing(dir)
	if err != nil {
		fmt.Fprintf(stderr, "collab-node qr: %v\n", err)
		return 1
	}
	printPairingOutput(stdout, pairing)
	return 0
}

func printPairingOutput(out io.Writer, pairing store.PairingOutput) {
	expiresIn := time.Until(pairing.ExpiresAt).Round(time.Second)
	if expiresIn < 0 {
		expiresIn = 0
	}
	fmt.Fprintln(out)
	fmt.Fprintln(out, "Scan this QR with the Collab Android app.")
	fmt.Fprintf(out, "Pairing QR expires %s (in %s).\n", pairing.ExpiresAt.Local().Format("2006-01-02 15:04:05 MST"), expiresIn)
	fmt.Fprintln(out, "Endpoints:")
	for _, ep := range pairing.Endpoints {
		fmt.Fprintf(out, "  %-5s %s\n", ep.Type, ep.URL)
	}
	fmt.Fprintln(out)
	fmt.Fprint(out, pairing.QR)
	if !strings.HasSuffix(pairing.QR, "\n") {
		fmt.Fprintln(out)
	}
	fmt.Fprintln(out)
}
