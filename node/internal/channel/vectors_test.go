package channel

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

type conformanceVectors struct {
	Key               string `json:"key"`
	Nonce             string `json:"nonce"`
	ClientNonce       string `json:"clientNonce"`
	SaltA             string `json:"saltA"`
	SaltN             string `json:"saltN"`
	RelaySecret       string `json:"relaySecret"`
	RelayNonce        string `json:"relayNonce"`
	NodeNonce         string `json:"nodeNonce"`
	FrameNonce        string `json:"frameNonce"`
	RegNonce          string `json:"regNonce"`
	AccessKey         string `json:"accessKey"`
	HelloMAC          string `json:"helloMac"`
	ConnKey           string `json:"connKey"`
	SealedFrame       string `json:"sealedFrame"`
	RegisterPlaintext string `json:"registerPlaintext"`
	RegKey            string `json:"regKey"`
	RegisterSeal      string `json:"registerSeal"`
	RegisteredMAC     string `json:"registeredMac"`
}

func loadVectors(t *testing.T) conformanceVectors {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join("testdata", "vectors.json"))
	if err != nil {
		t.Fatalf("read vectors: %v", err)
	}
	var v conformanceVectors
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatalf("decode vectors: %v", err)
	}
	return v
}

func mustB64(t *testing.T, field, s string) []byte {
	t.Helper()
	b, err := DecodeB64(s)
	if err != nil {
		t.Fatalf("%s: %v", field, err)
	}
	return b
}

func TestSharedConformanceVectors(t *testing.T) {
	v := loadVectors(t)
	key := mustB64(t, "key", v.Key)
	nonce := mustB64(t, "nonce", v.Nonce)
	clientNonce := mustB64(t, "clientNonce", v.ClientNonce)
	saltA := mustB64(t, "saltA", v.SaltA)
	saltN := mustB64(t, "saltN", v.SaltN)
	relaySecret := mustB64(t, "relaySecret", v.RelaySecret)
	relayNonce := mustB64(t, "relayNonce", v.RelayNonce)
	nodeNonce := mustB64(t, "nodeNonce", v.NodeNonce)
	frameNonce := mustB64(t, "frameNonce", v.FrameNonce)
	regNonce := mustB64(t, "regNonce", v.RegNonce)

	for _, tc := range []struct {
		name string
		got  []byte
		size int
	}{
		{"key", key, 32}, {"nonce", nonce, 16}, {"clientNonce", clientNonce, 16},
		{"saltA", saltA, 32}, {"saltN", saltN, 32}, {"relaySecret", relaySecret, 32},
		{"relayNonce", relayNonce, 16}, {"nodeNonce", nodeNonce, 16},
		{"frameNonce", frameNonce, 12}, {"regNonce", regNonce, 12},
	} {
		if len(tc.got) != tc.size {
			t.Fatalf("%s length = %d, want %d", tc.name, len(tc.got), tc.size)
		}
	}

	accessKey, err := DeriveAccessKey(key)
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(accessKey) != v.AccessKey {
		t.Fatalf("accessKey = %s, want %s", EncodeB64(accessKey), v.AccessKey)
	}
	mac, err := HelloMAC(accessKey, nonce, clientNonce)
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(mac) != v.HelloMAC {
		t.Fatalf("helloMac = %s, want %s", EncodeB64(mac), v.HelloMAC)
	}
	connKey, err := DeriveConnKey(key, saltA, saltN)
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(connKey) != v.ConnKey {
		t.Fatalf("connKey = %s, want %s", EncodeB64(connKey), v.ConnKey)
	}

	// Sealed frame with fixed nonce, seq 1, direction App->Node.
	sealer, err := NewSealer(connKey, DirAppToNode)
	if err != nil {
		t.Fatal(err)
	}
	frame, err := sealer.sealWithSeq(1, frameNonce, []byte("collab"))
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(frame) != v.SealedFrame {
		t.Fatalf("sealedFrame = %s, want %s", EncodeB64(frame), v.SealedFrame)
	}
	opener, err := NewOpener(connKey, DirAppToNode)
	if err != nil {
		t.Fatal(err)
	}
	wantFrame := mustB64(t, "sealedFrame", v.SealedFrame)
	pt, err := opener.Open(wantFrame)
	if err != nil || !bytes.Equal(pt, []byte("collab")) {
		t.Fatalf("open vector frame = %q err=%v", pt, err)
	}
	if _, err := opener.Open(wantFrame); err == nil {
		t.Fatal("replayed vector frame accepted")
	}

	// Registration plaintext, key, seal and MAC.
	payload := RegisterPayload{NodeID: "11111111-2222-3333-4444-555555555555", AccessKey: v.AccessKey}
	plaintext, err := json.Marshal(payload)
	if err != nil {
		t.Fatal(err)
	}
	if string(plaintext) != v.RegisterPlaintext {
		t.Fatalf("registerPlaintext = %s, want %s", plaintext, v.RegisterPlaintext)
	}
	regKey, err := DeriveRegKey(relaySecret, relayNonce)
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(regKey) != v.RegKey {
		t.Fatalf("regKey = %s, want %s", EncodeB64(regKey), v.RegKey)
	}
	seal, err := SealRegister(regKey, regNonce, plaintext)
	if err != nil {
		t.Fatal(err)
	}
	if EncodeB64(seal) != v.RegisterSeal {
		t.Fatalf("registerSeal = %s, want %s", EncodeB64(seal), v.RegisterSeal)
	}
	opened, err := OpenRegister(regKey, mustB64(t, "registerSeal", v.RegisterSeal))
	if err != nil || !bytes.Equal(opened, plaintext) {
		t.Fatalf("open register seal = %s err=%v", opened, err)
	}
	regMAC := RegisterMAC(relaySecret, nodeNonce)
	if EncodeB64(regMAC) != v.RegisteredMAC {
		t.Fatalf("registeredMac = %s, want %s", EncodeB64(regMAC), v.RegisteredMAC)
	}
}
