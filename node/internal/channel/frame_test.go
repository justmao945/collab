package channel

import (
	"bytes"
	"encoding/json"
	"errors"
	"strings"
	"testing"
)

func testKey(t *testing.T) []byte {
	t.Helper()
	key, err := RandomBytes(KeySize)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func TestFrameCodecSequenceReplayTamperVersion(t *testing.T) {
	key := testKey(t)
	sealer, err := NewSealer(key, DirAppToNode)
	if err != nil {
		t.Fatal(err)
	}
	opener, err := NewOpener(key, DirAppToNode)
	if err != nil {
		t.Fatal(err)
	}
	f1, err := sealer.Seal([]byte("one"))
	if err != nil {
		t.Fatal(err)
	}
	f2, err := sealer.Seal([]byte("two"))
	if err != nil {
		t.Fatal(err)
	}
	if f1[0] != FrameVersion || f2[0] != FrameVersion {
		t.Fatal("bad frame version byte")
	}
	if sealer.Seq() != 2 {
		t.Fatalf("seq = %d", sealer.Seq())
	}
	pt, err := opener.Open(f1)
	if err != nil || string(pt) != "one" {
		t.Fatalf("open f1 = %q err=%v", pt, err)
	}
	if _, err := opener.Open(f1); !errors.Is(err, ErrReplay) {
		t.Fatalf("replay f1 err = %v", err)
	}
	if _, err := opener.Open(f2); err != nil {
		t.Fatalf("open f2: %v", err)
	}
	if _, err := opener.Open(f1); !errors.Is(err, ErrReplay) {
		t.Fatalf("out-of-order f1 err = %v", err)
	}
	if _, err := opener.Open(f2); !errors.Is(err, ErrReplay) {
		t.Fatalf("replay f2 err = %v", err)
	}

	// Tampering with any byte of a fresh frame must fail AEAD.
	f3, _ := sealer.Seal([]byte("three"))
	for _, idx := range []int{9, 10, 20, FrameHeaderSize, len(f3) - 1} {
		bad := append([]byte(nil), f3...)
		bad[idx] ^= 0x01
		if _, err := opener.Open(bad); err == nil {
			t.Fatalf("tampered byte %d accepted", idx)
		}
	}
	// Wrong version / short / oversized frames are rejected by the caller's
	// crypto code with stable errors.
	badVer := append([]byte(nil), f3...)
	badVer[0] = 2
	if _, err := opener.Open(badVer); !errors.Is(err, ErrBadVersion) {
		t.Fatalf("bad version err = %v", err)
	}
	if _, err := opener.Open(make([]byte, MinSealedFrameBytes-1)); !errors.Is(err, ErrBadFrame) {
		t.Fatalf("short frame err = %v", err)
	}
	if _, err := opener.Open(make([]byte, MaxSealedFrameBytes+1)); !errors.Is(err, ErrFrameTooLarge) {
		t.Fatalf("oversized frame err = %v", err)
	}
	// AAD binds direction: a Node->App frame cannot be opened as App->Node.
	nodeSealer, _ := NewSealer(key, DirNodeToApp)
	nf, _ := nodeSealer.Seal([]byte("dir"))
	if _, err := opener.Open(nf); err == nil {
		t.Fatal("wrong-direction frame accepted")
	}
}

func TestRequestResponseEncodingAndValidation(t *testing.T) {
	req := Request{
		ID: "req-1", Method: "POST", Path: "/v1/workers?limit=2",
		Headers: map[string]string{"Authorization": "Bearer abc", "Content-Type": "application/json"},
		Body:    []byte("hello"),
	}
	raw, err := EncodeRequest(req)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), `"body":"aGVsbG8="`) {
		t.Fatalf("body not standard padded base64: %s", raw)
	}
	got, err := DecodeRequest(raw)
	if err != nil || got.ID != req.ID || got.Method != req.Method || got.Path != req.Path || !bytes.Equal(got.Body, req.Body) {
		t.Fatalf("decoded request = %+v err=%v", got, err)
	}
	emptyRaw, err := EncodeRequest(Request{ID: "r2", Method: "GET", Path: "/v1/node", Headers: map[string]string{}})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(emptyRaw), `"body"`) {
		t.Fatalf("empty request body was not omitted: %s", emptyRaw)
	}
	if !strings.Contains(string(emptyRaw), `"headers":{}`) {
		t.Fatalf("headers object missing: %s", emptyRaw)
	}
	got, err = DecodeRequest(emptyRaw)
	if err != nil || len(got.Body) != 0 {
		t.Fatalf("empty request decode = %+v err=%v", got, err)
	}

	for _, tc := range []struct {
		name string
		req  Request
	}{
		{"empty id", Request{ID: "", Method: "GET", Path: "/v1/node"}},
		{"long id", Request{ID: strings.Repeat("a", 65), Method: "GET", Path: "/v1/node"}},
		{"bad method", Request{ID: "x", Method: "GET POST", Path: "/v1/node"}},
		{"relative path", Request{ID: "x", Method: "GET", Path: "v1/node"}},
		{"header injection", Request{ID: "x", Method: "GET", Path: "/v1/node", Headers: map[string]string{"X-Test": "a\r\nb"}}},
	} {
		if _, err := EncodeRequest(tc.req); err == nil {
			t.Fatalf("%s: encoded invalid request", tc.name)
		}
	}
	for _, raw := range []string{`{`, `[]`, `{"id":"x","method":"GET","path":"/","body":"!!!"}`, `{"id":"x","method":"GET","path":"/"}{}`} {
		if _, err := DecodeRequest([]byte(raw)); err == nil {
			t.Fatalf("DecodeRequest(%s) accepted", raw)
		}
	}

	resp := Response{ID: "req-1", Status: 201, Headers: map[string]string{"Content-Type": "application/json"}, Body: []byte("{}")}
	rraw, err := EncodeResponse(resp)
	if err != nil {
		t.Fatal(err)
	}
	dresp, err := DecodeResponse(rraw)
	if err != nil || dresp.Status != 201 || string(dresp.Body) != "{}" || dresp.Headers["Content-Type"] != "application/json" {
		t.Fatalf("decoded response = %+v err=%v", dresp, err)
	}
	emptyResp, _ := EncodeResponse(Response{ID: "x", Status: 200, Headers: map[string]string{}})
	if strings.Contains(string(emptyResp), `"body"`) {
		t.Fatalf("empty response body included: %s", emptyResp)
	}
	if _, err := EncodeResponse(Response{ID: "x", Status: 0}); err == nil {
		t.Fatal("invalid status encoded")
	}
}

func TestProtocolControlAndRelayFrames(t *testing.T) {
	if _, err := ControlType([]byte(`{"type":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	for _, raw := range []string{`{`, `[]`, `null`, `{"type":1}`, `{"x":1}`} {
		if _, err := ControlType([]byte(raw)); err == nil {
			t.Fatalf("ControlType(%s) accepted", raw)
		}
	}
	if err := ParsePing(PingBytes()); err != nil {
		t.Fatal(err)
	}
	if err := ParsePong(PongBytes()); err != nil {
		t.Fatal(err)
	}
	if err := ParsePing([]byte(`{"type":"ping","extra":1}`)); err == nil {
		t.Fatal("ping with extra field accepted")
	}
	if err := ParsePing([]byte(`{"type":"bogus"}`)); err == nil {
		t.Fatal("unknown control type accepted")
	}
	// Challenge/hello/welcome strict field validation.
	ch, nonce, err := NewChallenge()
	if err != nil || len(nonce) != 16 {
		t.Fatalf("challenge = %+v nonce=%d err=%v", ch, len(nonce), err)
	}
	rawCh, _ := MarshalChallenge(ch)
	_, parsedNonce, err := ParseChallenge(rawCh)
	if err != nil || !bytes.Equal(parsedNonce, nonce) {
		t.Fatalf("parse challenge err=%v", err)
	}
	key := testKey(t)
	ak, _ := DeriveAccessKey(key)
	cn := bytes.Repeat([]byte{3}, 16)
	sa := bytes.Repeat([]byte{4}, 32)
	mac, _ := HelloMAC(ak, nonce, cn)
	h := Hello{Type: "hello", V: 1, NodeID: "11111111-2222-3333-4444-555555555555", ClientNonce: EncodeB64(cn), SaltA: EncodeB64(sa), MAC: EncodeB64(mac)}
	rawH, _ := MarshalHello(h)
	parsed, err := ParseHello(rawH)
	if err != nil || parsed.NodeID != h.NodeID {
		t.Fatalf("parse hello err=%v", err)
	}
	if _, err := ParseHello([]byte(`{"type":"hello","v":1,"nodeId":"x","extra":true}`)); err == nil {
		t.Fatal("hello with unknown field accepted")
	}
	if _, err := ParseHello([]byte(`{"type":"hello","v":2,"nodeId":"x","clientNonce":"` + EncodeB64(cn) + `","saltA":"` + EncodeB64(sa) + `","mac":"` + EncodeB64(mac) + `"}`)); err == nil {
		t.Fatal("hello wrong version accepted")
	}
	w := Welcome{Type: "welcome", V: 1, SaltN: EncodeB64(bytes.Repeat([]byte{5}, 32)), NodeName: "node", Version: "0.1.0"}
	rawW, _ := MarshalWelcome(w)
	parsedW, saltN, err := ParseWelcome(rawW)
	if err != nil || parsedW.NodeName != "node" || len(saltN) != 32 {
		t.Fatalf("parse welcome err=%v", err)
	}
	// Relay framing.
	frame, err := EncodeRelayFrame("conn-1", RelayKindBinary, []byte("payload"))
	if err != nil {
		t.Fatal(err)
	}
	id, kind, payload, err := DecodeRelayFrame(frame)
	if err != nil || id != "conn-1" || kind != RelayKindBinary || string(payload) != "payload" {
		t.Fatalf("decode relay frame = %q %d %q err=%v", id, kind, payload, err)
	}
	for _, bad := range [][]byte{
		nil, {0xC0, 1, 'a', 1}, {0xC1, 0, 1}, {0xC1, 2, 'a', 1}, {0xC1, 6, 'a', 'b', 'c', 'd', 'e', 'f'},
		{0xC1, 1, 'a', 9},
	} {
		if _, _, _, err := DecodeRelayFrame(bad); err == nil {
			t.Fatalf("DecodeRelayFrame(%v) accepted", bad)
		}
	}
	if _, err := EncodeRelayFrame("", RelayKindText, nil); err == nil {
		t.Fatal("empty conn id encoded")
	}
	// Base64 canonical checks.
	if _, err := DecodeB64("AQ=="); err != nil {
		t.Fatalf("valid padded b64 rejected: %v", err)
	}
	for _, s := range []string{"AQ", "AQ= =", " AQ==", "AR==", "AQ==\n"} {
		if _, err := DecodeB64(s); err == nil {
			t.Fatalf("DecodeB64(%q) accepted", s)
		}
	}
	// Relay payload field ordering.
	p := RegisterPayload{NodeID: "n", AccessKey: "a"}
	rawP, _ := json.Marshal(p)
	if string(rawP) != `{"nodeId":"n","accessKey":"a"}` {
		t.Fatalf("register payload order = %s", rawP)
	}
}
