// Package omprpc is a minimal JSONL client for `omp --mode rpc`. It negotiates
// protocol v2, reassembles rpc_chunk frames, correlates command responses by
// id, and queues session events for one Worker runtime.
package omprpc

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"unicode/utf8"
)

const (
	// MaxPhysicalFrameBytes is the protocol v1/v2 physical stdout frame cap
	// including the trailing newline.
	MaxPhysicalFrameBytes = 1 << 20
	// MaxReassembledFrameBytes is the protocol v2 logical frame cap.
	MaxReassembledFrameBytes = 64 << 20
)

// Ready is the initial startup frame advertised by omp.
type Ready struct {
	Type                           string `json:"type"`
	ProtocolVersion                int    `json:"protocolVersion"`
	SupportedProtocolVersions      []int  `json:"supportedProtocolVersions"`
	MaxFrameBytes                  int    `json:"maxFrameBytes"`
	MaxReassembledFrameBytes       int    `json:"maxReassembledFrameBytes"`
	SupportsBashExcludeFromContext bool   `json:"supportsBashExcludeFromContext"`
}

// Response is one RpcResponse frame. Error stays raw because prompt_result
// errors are objects while command failures carry a string.
type Response struct {
	Type    string          `json:"type"`
	ID      string          `json:"id"`
	Command string          `json:"command"`
	Success bool            `json:"success"`
	Error   json.RawMessage `json:"error"`
	Code    string          `json:"code"`
	Data    json.RawMessage `json:"data"`
}

// ErrorText returns a bounded textual form of a failed command error.
func (r Response) ErrorText() string {
	if len(bytes.TrimSpace(r.Error)) == 0 {
		return ""
	}
	var s string
	if err := json.Unmarshal(r.Error, &s); err == nil {
		return s
	}
	var obj struct {
		Message string `json:"message"`
	}
	if err := json.Unmarshal(r.Error, &obj); err == nil && obj.Message != "" {
		return obj.Message
	}
	return string(r.Error)
}

// Frame is one protocol event frame (everything except ready, response, and
// rpc_chunk). Raw is the complete logical JSON object.
type Frame struct {
	Type string
	Raw  json.RawMessage
}

type chunkFrame struct {
	Type       string `json:"type"`
	ChunkID    string `json:"chunkId"`
	Index      *int   `json:"index"`
	Count      *int   `json:"count"`
	ByteLength *int   `json:"byteLength"`
	Data       string `json:"data"`
}

type chunkState struct {
	active     bool
	chunkID    string
	count      int
	byteLength int
	nextIndex  int
	buf        bytes.Buffer
}

type decoder struct {
	r              *bufio.Reader
	maxPhysical    int
	maxReassembled int
	chunk          chunkState
}

func newDecoder(r io.Reader) *decoder {
	return &decoder{
		r:              bufio.NewReaderSize(r, 64*1024),
		maxPhysical:    MaxPhysicalFrameBytes,
		maxReassembled: MaxReassembledFrameBytes,
	}
}

func (d *decoder) setReassembledLimit(n int) {
	if n > 0 && n <= MaxReassembledFrameBytes {
		d.maxReassembled = n
	}
}

func (d *decoder) readPhysical() ([]byte, error) {
	max := d.maxPhysical
	if max <= 0 || max > MaxPhysicalFrameBytes {
		max = MaxPhysicalFrameBytes
	}
	var buf []byte
	for {
		frag, err := d.r.ReadSlice('\n')
		if len(buf)+len(frag) > max {
			return nil, fmt.Errorf("omp rpc: physical frame exceeds %d bytes", max)
		}
		buf = append(buf, frag...)
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if err != nil {
			if errors.Is(err, io.EOF) && len(buf) == 0 {
				return nil, io.EOF
			}
			if errors.Is(err, io.EOF) {
				return nil, io.ErrUnexpectedEOF
			}
			return nil, err
		}
		break
	}
	if len(buf) == 0 || buf[len(buf)-1] != '\n' {
		return nil, io.ErrUnexpectedEOF
	}
	line := buf[:len(buf)-1]
	if len(line) > 0 && line[len(line)-1] == '\r' {
		line = line[:len(line)-1]
	}
	if len(bytes.TrimSpace(line)) == 0 {
		return nil, errors.New("omp rpc: empty frame")
	}
	return line, nil
}

func frameType(raw []byte) (string, error) {
	if !utf8.Valid(raw) {
		return "", errors.New("omp rpc: frame is not valid UTF-8")
	}
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 || trimmed[0] != '{' {
		return "", errors.New("omp rpc: frame is not a JSON object")
	}
	var probe struct {
		Type string `json:"type"`
	}
	if err := json.Unmarshal(trimmed, &probe); err != nil {
		return "", fmt.Errorf("omp rpc: malformed frame: %w", err)
	}
	if probe.Type == "" {
		return "", errors.New("omp rpc: frame is missing type")
	}
	return probe.Type, nil
}

func decodeReady(raw []byte) (Ready, error) {
	var ready Ready
	if err := json.Unmarshal(raw, &ready); err != nil {
		return Ready{}, fmt.Errorf("omp rpc: malformed ready frame: %w", err)
	}
	if ready.Type != "ready" {
		return Ready{}, errors.New("omp rpc: unexpected ready frame type")
	}
	return ready, nil
}

func decodeResponse(raw []byte) (Response, error) {
	var resp Response
	if err := json.Unmarshal(raw, &resp); err != nil {
		return Response{}, fmt.Errorf("omp rpc: malformed response frame: %w", err)
	}
	if resp.Type != "response" {
		return Response{}, errors.New("omp rpc: unexpected response frame type")
	}
	return resp, nil
}

// readLogical returns one complete logical JSON frame, reassembling protocol
// v2 rpc_chunk sequences and rejecting interleaved or malformed sequences.
func (d *decoder) readLogical() ([]byte, error) {
	for {
		line, err := d.readPhysical()
		if err != nil {
			return nil, err
		}
		kind, err := frameType(line)
		if err != nil {
			return nil, err
		}
		if kind != "rpc_chunk" {
			if d.chunk.active {
				return nil, errors.New("omp rpc: interrupted rpc_chunk sequence")
			}
			return append([]byte(nil), line...), nil
		}
		done, err := d.consumeChunk(line)
		if err != nil {
			return nil, err
		}
		if done {
			raw := append([]byte(nil), d.chunk.buf.Bytes()...)
			d.chunk = chunkState{}
			if !utf8.Valid(raw) {
				return nil, errors.New("omp rpc: reassembled frame is not valid UTF-8")
			}
			if _, err := frameType(raw); err != nil {
				return nil, fmt.Errorf("omp rpc: malformed reassembled frame: %w", err)
			}
			return raw, nil
		}
	}
}

func (d *decoder) consumeChunk(line []byte) (bool, error) {
	var chunk chunkFrame
	if err := json.Unmarshal(line, &chunk); err != nil {
		return false, fmt.Errorf("omp rpc: malformed rpc_chunk frame: %w", err)
	}
	if chunk.ChunkID == "" || chunk.Index == nil || chunk.Count == nil || chunk.ByteLength == nil {
		return false, errors.New("omp rpc: rpc_chunk is missing required fields")
	}
	index, count, byteLength := *chunk.Index, *chunk.Count, *chunk.ByteLength
	if count < 1 || count > 1<<20 || index < 0 || index >= count {
		return false, errors.New("omp rpc: rpc_chunk has invalid index/count")
	}
	if byteLength < 1 || byteLength > d.maxReassembled {
		return false, fmt.Errorf("omp rpc: rpc_chunk byteLength %d exceeds the %d byte limit", byteLength, d.maxReassembled)
	}
	if !d.chunk.active {
		if index != 0 {
			return false, errors.New("omp rpc: rpc_chunk sequence must start at index 0")
		}
		d.chunk = chunkState{active: true, chunkID: chunk.ChunkID, count: count, byteLength: byteLength, nextIndex: 0}
	} else {
		if chunk.ChunkID != d.chunk.chunkID || count != d.chunk.count || byteLength != d.chunk.byteLength {
			return false, errors.New("omp rpc: interleaved or mismatched rpc_chunk sequence")
		}
		if index != d.chunk.nextIndex {
			return false, fmt.Errorf("omp rpc: rpc_chunk index %d out of order (want %d)", index, d.chunk.nextIndex)
		}
	}
	decoded, err := decodeChunkData(chunk.Data)
	if err != nil {
		return false, err
	}
	if d.chunk.buf.Len()+len(decoded) > d.chunk.byteLength {
		return false, errors.New("omp rpc: rpc_chunk data exceeds declared byteLength")
	}
	d.chunk.buf.Write(decoded)
	d.chunk.nextIndex++
	if d.chunk.nextIndex < d.chunk.count {
		return false, nil
	}
	if d.chunk.buf.Len() != d.chunk.byteLength {
		return false, fmt.Errorf("omp rpc: rpc_chunk reassembled %d bytes, declared %d", d.chunk.buf.Len(), d.chunk.byteLength)
	}
	return true, nil
}

func decodeChunkData(data string) ([]byte, error) {
	decoded, err := base64.StdEncoding.DecodeString(data)
	if err != nil {
		decoded, err = base64.RawStdEncoding.DecodeString(data)
	}
	if err != nil {
		return nil, errors.New("omp rpc: rpc_chunk data is not valid base64")
	}
	return decoded, nil
}
