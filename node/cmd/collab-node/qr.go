package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"strings"
	"time"

	"collab/node/internal/api"
	"collab/node/internal/config"
	"collab/node/internal/control"
)

func runQR(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("qr", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dataDir := fs.String("dataDir", config.DefaultDataDir(), "persistent data directory of the running Node (default $XDG_DATA_HOME/collab or ~/.local/share/collab)")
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
	pairing, err := control.NewClient(dir).CreatePairing(context.Background())
	if err != nil {
		fmt.Fprintf(stderr, "collab-node qr: %v\n", err)
		return 1
	}
	printPairingOutput(stdout, api.TerminalPairing{
		Code:      pairing.Code,
		ExpiresAt: pairing.ExpiresAt,
		Payload:   pairing.Payload,
		QR:        pairing.QR,
	})
	return 0
}

func printPairingOutput(out io.Writer, pairing api.TerminalPairing) {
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
	_, _ = fmt.Fprintln(out)
}
