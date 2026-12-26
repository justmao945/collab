package omp

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

func TestFrameAssemblerPlainAndChunks(t *testing.T) {
	var a FrameAssembler
	frame, ok, err := a.Push([]byte(`{"type":"ready","protocolVersion":1}`))
	if err != nil || !ok || !strings.Contains(string(frame), `"ready"`) {
		t.Fatalf("plain frame: %v %v %s", err, ok, frame)
	}
	// Build a >1MiB JSON frame split into chunks.
	big := `{"type":"agent_end","messages":[{"role":"assistant","content":[{"type":"text","text":"` + strings.Repeat("x", 1200000) + `"}]}]}`
	raw := []byte(big)
	chunkSize := 64 * 1024
	count := (len(raw) + chunkSize - 1) / chunkSize
	var out json.RawMessage
	for i := 0; i < count; i++ {
		end := i*chunkSize + chunkSize
		if end > len(raw) {
			end = len(raw)
		}
		line, _ := json.Marshal(map[string]any{
			"type":       "rpc_chunk",
			"chunkId":    "rpc-1",
			"index":      i,
			"count":      count,
			"byteLength": len(raw),
			"data":       base64.StdEncoding.EncodeToString(raw[i*chunkSize : end]),
		})
		f, ok, err := a.Push(line)
		if err != nil {
			t.Fatalf("chunk %d: %v", i, err)
		}
		if ok {
			if i != count-1 {
				t.Fatalf("frame completed early at chunk %d", i)
			}
			out = f
		}
	}
	if string(out) != big {
		t.Fatalf("reassembled mismatch len=%d want=%d", len(out), len(big))
	}
}

func TestFrameAssemblerRejectsBadChunks(t *testing.T) {
	var a FrameAssembler
	chunk := func(id string, idx, count, byteLen int, data string) []byte {
		b, _ := json.Marshal(map[string]any{
			"type": "rpc_chunk", "chunkId": id, "index": idx, "count": count,
			"byteLength": byteLen, "data": base64.StdEncoding.EncodeToString([]byte(data)),
		})
		return b
	}
	if _, _, err := a.Push(chunk("x", 1, 2, maxFrameBytes+1, "{}")); err == nil {
		t.Fatal("missing chunk 0 accepted")
	}
	if _, _, err := a.Push(chunk("x", 0, 2, maxFrameBytes+1, "{")); err != nil {
		t.Fatalf("valid first chunk: %v", err)
	}
	if _, _, err := a.Push([]byte(`{"type":"response"}`)); err == nil {
		t.Fatal("interrupted chunk sequence accepted")
	}
	_ = fmt.Sprintf
}
