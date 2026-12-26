package omp

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
)

const (
	maxFrameBytes = 1 << 20
	maxFrameSize  = 64 << 20
	maxChunks     = 1024
	chunkDataMax  = 64 << 10
)

// FrameAssembler decodes newline-delimited JSON frames and reassembles
// protocol-v2 rpc_chunk sequences emitted by omp.
type FrameAssembler struct {
	active *chunkSet
}

type chunkSet struct {
	id         string
	count      int
	byteLength int
	next       int
	buf        []byte
}

// Push processes one JSON line. It returns a complete frame when one is ready.
func (a *FrameAssembler) Push(line []byte) (json.RawMessage, bool, error) {
	var header struct {
		Type string `json:"type"`
	}
	if err := json.Unmarshal(line, &header); err != nil {
		return nil, false, fmt.Errorf("parse RPC frame: %w", err)
	}
	if header.Type != "rpc_chunk" {
		if a.active != nil {
			return nil, false, errors.New("rpc chunk sequence interrupted")
		}
		if !json.Valid(line) {
			return nil, false, errors.New("invalid RPC frame JSON")
		}
		return json.RawMessage(append([]byte(nil), line...)), true, nil
	}
	var probe struct {
		Type       string `json:"type"`
		ChunkID    string `json:"chunkId"`
		Index      int    `json:"index"`
		Count      int    `json:"count"`
		ByteLength int    `json:"byteLength"`
		Data       string `json:"data"`
	}
	if err := json.Unmarshal(line, &probe); err != nil {
		a.active = nil
		return nil, false, fmt.Errorf("parse rpc chunk: %w", err)
	}
	if probe.ChunkID == "" || len(probe.ChunkID) > 128 || probe.Count < 2 || probe.Count > maxChunks ||
		probe.Index < 0 || probe.Index >= probe.Count || probe.ByteLength < maxFrameBytes || probe.ByteLength > maxFrameSize {
		a.active = nil
		return nil, false, errors.New("invalid rpc chunk metadata")
	}
	if probe.Index == 0 {
		if a.active != nil {
			return nil, false, errors.New("rpc chunk sequence restarted")
		}
		a.active = &chunkSet{id: probe.ChunkID, count: probe.Count, byteLength: probe.ByteLength}
	}
	c := a.active
	if c == nil {
		return nil, false, errors.New("rpc chunk sequence missing start")
	}
	if c.id != probe.ChunkID || c.count != probe.Count || c.byteLength != probe.ByteLength || c.next != probe.Index {
		a.active = nil
		return nil, false, errors.New("rpc chunk sequence mismatch")
	}
	chunk, err := base64.StdEncoding.DecodeString(probe.Data)
	if err != nil {
		a.active = nil
		return nil, false, errors.New("invalid rpc chunk base64")
	}
	if len(chunk) > chunkDataMax || len(c.buf)+len(chunk) > c.byteLength {
		a.active = nil
		return nil, false, errors.New("rpc chunk exceeds declared bounds")
	}
	c.buf = append(c.buf, chunk...)
	c.next++
	if c.next < c.count {
		return nil, false, nil
	}
	a.active = nil
	if len(c.buf) != c.byteLength {
		return nil, false, errors.New("rpc chunk length mismatch")
	}
	if !json.Valid(c.buf) {
		return nil, false, errors.New("reassembled RPC frame is not valid JSON")
	}
	return json.RawMessage(c.buf), true, nil
}
