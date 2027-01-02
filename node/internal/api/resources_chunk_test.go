package api

import (
	"encoding/base64"
	"encoding/json"
	"net/http"
	"testing"
)

func patternBytes(n int) []byte {
	out := make([]byte, n)
	for i := range out {
		out[i] = byte((i*31 + 7) & 0xff)
	}
	return out
}

type contentChunk struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Mime       string `json:"mime"`
	Offset     int64  `json:"offset"`
	NextOffset int64  `json:"nextOffset"`
	EOF        bool   `json:"eof"`
	TotalSize  int64  `json:"totalSize"`
	SHA256     string `json:"sha256"`
	DataBase64 string `json:"dataBase64"`
}

func fetchChunk(t *testing.T, env *apiEnv, body map[string]any) contentChunk {
	t.Helper()
	status, raw := env.do(http.MethodPost, "/v1/resources/content", body, env.token)
	if status != 200 {
		t.Fatalf("content %v status=%d body=%s", body, status, raw)
	}
	var out contentChunk
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatalf("decode content %s: %v", raw, err)
	}
	return out
}

func TestResourcesContentChunkingAndClamping(t *testing.T) {
	env := newAPIEnv(t)
	createTerminalWorker(t, env, terminalWorkerRecord("w-chunk", "idle", "done", ""))
	art := artifactsRootForTest(t, env, "w-chunk")
	const size = 5 << 19 // 2.5 MiB
	data := patternBytes(size)
	writeResourceFile(t, art, "big.bin", data)

	status, raw := env.do(http.MethodPost, "/v1/resources/list", map[string]any{"workerId": "w-chunk"}, env.token)
	if status != 200 {
		t.Fatalf("list status=%d body=%s", status, raw)
	}
	out := decodeResourceList(t, raw)
	if len(out.Resources) != 1 {
		t.Fatalf("resources = %v", out.Resources)
	}
	id, _ := out.Resources[0]["id"].(string)
	if id == "" {
		t.Fatalf("missing resource id: %v", out.Resources)
	}
	wantSHA := sha256Hex(data)

	// Default length (and explicit 0) reads 1 MiB chunks.
	var assembled []byte
	var offset int64
	chunks := 0
	for {
		chunk := fetchChunk(t, env, map[string]any{"id": id, "offset": offset, "length": 0})
		decoded, err := base64.StdEncoding.DecodeString(chunk.DataBase64)
		if err != nil {
			t.Fatal(err)
		}
		if chunk.TotalSize != size || chunk.SHA256 != wantSHA || chunk.ID != id || chunk.Name != "big.bin" ||
			chunk.Offset != offset || chunk.NextOffset != offset+int64(len(decoded)) {
			t.Fatalf("chunk metadata = %+v", chunk)
		}
		if len(decoded) > 1<<20 {
			t.Fatalf("default chunk length = %d, want <= 1 MiB", len(decoded))
		}
		assembled = append(assembled, decoded...)
		offset = chunk.NextOffset
		chunks++
		if chunk.EOF {
			break
		}
		if chunks > 10 {
			t.Fatal("default chunking did not terminate")
		}
	}
	if chunks != 3 || len(assembled) != size || string(assembled) != string(data) {
		t.Fatalf("assembled chunks=%d len=%d, want 3 chunks of %d bytes", chunks, len(assembled), size)
	}

	// A 3 MiB length request clamps to 2 MiB per chunk.
	first := fetchChunk(t, env, map[string]any{"id": id, "offset": 0, "length": 3 << 20})
	firstData, err := base64.StdEncoding.DecodeString(first.DataBase64)
	if err != nil {
		t.Fatal(err)
	}
	if len(firstData) != 2<<20 || first.EOF || first.NextOffset != 2<<20 || first.SHA256 != wantSHA {
		t.Fatalf("clamped first chunk = len %d eof=%v next=%d", len(firstData), first.EOF, first.NextOffset)
	}
	second := fetchChunk(t, env, map[string]any{"id": id, "offset": first.NextOffset, "length": 3 << 20})
	secondData, err := base64.StdEncoding.DecodeString(second.DataBase64)
	if err != nil {
		t.Fatal(err)
	}
	if len(secondData) != size-(2<<20) || !second.EOF || second.NextOffset != size || second.SHA256 != wantSHA {
		t.Fatalf("clamped second chunk = len %d eof=%v next=%d", len(secondData), second.EOF, second.NextOffset)
	}
	if string(append(firstData, secondData...)) != string(data) {
		t.Fatal("clamped chunks do not reassemble exact bytes")
	}

	// offset == sizeBytes is a valid empty EOF chunk.
	atEnd := fetchChunk(t, env, map[string]any{"id": id, "offset": size, "length": 1024})
	if !atEnd.EOF || atEnd.Offset != size || atEnd.NextOffset != size || atEnd.DataBase64 != "" ||
		atEnd.TotalSize != size || atEnd.SHA256 != wantSHA {
		t.Fatalf("end chunk = %+v", atEnd)
	}

	// Negative offsets are rejected.
	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": id, "offset": -1}, env.token)
	if status != 400 || responseErrorCode(t, raw) != "invalid_request" {
		t.Fatalf("negative offset status=%d body=%s", status, raw)
	}

	// Required id remains validated.
	status, raw = env.do(http.MethodPost, "/v1/resources/content", map[string]any{"id": ""}, env.token)
	if status != 400 || responseErrorCode(t, raw) != "invalid_request" {
		t.Fatalf("blank id status=%d body=%s", status, raw)
	}
}
