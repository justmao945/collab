//go:build !collabtestprovider

package main

import "collab/node/internal/provider"

// buildStreamer returns nil so api.New constructs the production allowlisted
// provider client backed by encrypted SQLite credentials. There is no
// environment fallback and no runtime endpoint override.
func buildStreamer() provider.Streamer {
	return nil
}
