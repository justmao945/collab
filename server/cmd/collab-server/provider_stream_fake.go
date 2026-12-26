//go:build collabtestprovider

package main

import (
	"collab/server/internal/fakeprovider"
	"collab/server/internal/provider"
)

// buildStreamer is compiled only into test/fixture binaries built with
// -tags collabtestprovider. Production builds never include the fake.
func buildStreamer() provider.Streamer {
	return fakeprovider.New()
}
