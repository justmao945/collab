//go:build !collabtestprovider

package main

import "collab/server/internal/provider"

// buildStreamer returns the production allowlisted provider client. There is
// no runtime endpoint override; credentials come only from server env.
func buildStreamer() provider.Streamer {
	return provider.New(provider.KeysFromEnv(), nil)
}
