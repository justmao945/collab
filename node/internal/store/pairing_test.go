package store

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"collab/node/internal/model"
)

func TestPairingQRFileFlowAndInodeStability(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	out, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatalf("GeneratePairing: %v", err)
	}
	var payload struct {
		V         int    `json:"v"`
		NodeID    string `json:"nodeId"`
		Name      string `json:"name"`
		Key       string `json:"key"`
		Endpoints []struct {
			Type string `json:"type"`
			URL  string `json:"url"`
		} `json:"endpoints"`
		Code string `json:"code"`
	}
	if err := json.Unmarshal([]byte(out.Payload), &payload); err != nil {
		t.Fatal(err)
	}
	if payload.V != 2 || payload.NodeID != env.cfg.NodeID || payload.Name != env.cfg.NodeName || payload.Code != out.Code {
		t.Fatalf("QR payload = %+v", payload)
	}
	channelKey, keyErr := LoadOrCreateChannelKey(env.dir)
	if keyErr != nil || payload.Key != base64.StdEncoding.EncodeToString(channelKey) {
		t.Fatalf("QR key does not match channel.json: %q", payload.Key)
	}
	if len(payload.Endpoints) != 1 || payload.Endpoints[0].Type != "lan" || payload.Endpoints[0].URL != "ws://127.0.0.1:7443" {
		t.Fatalf("QR endpoints = %+v", payload.Endpoints)
	}
	var keys map[string]json.RawMessage
	if err := json.Unmarshal([]byte(out.Payload), &keys); err != nil {
		t.Fatal(err)
	}
	if len(keys) != 6 || keys["v"] == nil || keys["nodeId"] == nil || keys["name"] == nil ||
		keys["key"] == nil || keys["endpoints"] == nil || keys["code"] == nil || keys["origin"] != nil {
		t.Fatalf("QR payload keys = %v", keys)
	}
	if strings.Contains(out.Payload, env.cfg.ProviderKeys["opencode-go"]) || strings.Contains(out.Payload, "token") {
		t.Fatalf("QR leaked secret fields: %s", out.Payload)
	}
	pairingPath := filepath.Join(env.dir, "pairing.json")
	pairInfo, _ := os.Stat(pairingPath)
	if pairInfo.Mode().Perm() != 0o600 {
		t.Fatalf("pairing mode = %v", pairInfo.Mode().Perm())
	}
	raw, _ := os.ReadFile(pairingPath)
	if strings.Contains(string(raw), out.Code) {
		t.Fatalf("pairing.json persisted plaintext code: %s", raw)
	}
	var st pairingState
	if err := json.Unmarshal(raw, &st); err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256([]byte(out.Code))
	if st.NodeID != env.cfg.NodeID || st.Used || st.CodeHash != hex.EncodeToString(sum[:]) {
		t.Fatalf("pairing state = %+v", st)
	}
	if exp, _ := time.Parse(time.RFC3339Nano, st.ExpiresAt); time.Until(exp) < 4*time.Minute || time.Until(exp) > 6*time.Minute {
		t.Fatalf("pairing expiry = %v", exp)
	}

	// Wrong nodeId is rejected without consuming the code.
	if _, _, err := env.st.ConsumePairing("wrong-node", out.Code, "phone"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("wrong nodeId err = %v", err)
	}
	raw, _ = os.ReadFile(pairingPath)
	_ = json.Unmarshal(raw, &st)
	if st.Used {
		t.Fatal("wrong nodeId consumed pairing code")
	}
	// Wrong code is rejected without consuming.
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, "wrong-code", "phone"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("wrong code err = %v", err)
	}
	deviceID, token, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone")
	if err != nil || deviceID == "" || token == "" {
		t.Fatalf("consume = id=%q token len=%d err=%v", deviceID, len(token), err)
	}
	raw, _ = os.ReadFile(pairingPath)
	_ = json.Unmarshal(raw, &st)
	if !st.Used {
		t.Fatal("pairing code not marked used")
	}
	// Reuse must fail closed.
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone2"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("reuse err = %v", err)
	}
	devRaw, err := os.ReadFile(filepath.Join(env.dir, "devices.json"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(devRaw), `"nodeId": "`+env.cfg.NodeID+`"`) || !strings.Contains(string(devRaw), `"tokenHash"`) {
		t.Fatalf("devices.json = %s", devRaw)
	}
	if strings.Contains(string(devRaw), token) {
		t.Fatal("plaintext device token stored in devices.json")
	}
	tokenHash := sha256.Sum256([]byte(token))
	hashHex := hex.EncodeToString(tokenHash[:])
	if _, err := env.st.FindActiveDeviceByTokenHash(hashHex); err != nil {
		t.Fatalf("device auth lookup: %v", err)
	}
	// Fresh qr invalidates the previous unused code; inode never changes.
	fresh1, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	fresh2, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	info2, _ := os.Stat(pairingPath)
	if !os.SameFile(pairInfo, info2) {
		t.Fatal("pairing.json lock target inode changed")
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, fresh1.Code, "p1"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("superseded qr err = %v", err)
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, fresh2.Code, "p2"); err != nil {
		t.Fatalf("latest qr consume err = %v", err)
	}
	// Node startup does not clear pairing.json.
	fresh3, _ := GeneratePairing(env.dir)
	st2 := env.reopen()
	if _, _, err := st2.ConsumePairing(env.cfg.NodeID, fresh3.Code, "p3"); err != nil {
		t.Fatalf("pair after Node reopen err = %v", err)
	}
}

func TestPairingExpiredCorruptAndLimit(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	pairingPath := filepath.Join(env.dir, "pairing.json")

	// Corrupt file rejects pair and next qr repairs it.
	if err := os.WriteFile(pairingPath, []byte(`{"version":1,torn`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, "code", "phone"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("corrupt pairing err = %v", err)
	}
	out, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatalf("qr did not repair corrupt pairing file: %v", err)
	}
	// Expired file rejects and is not marked used.
	expired := pairingState{Version: 1, NodeID: env.cfg.NodeID, CodeHash: hashHex(out.Code),
		ExpiresAt: time.Now().Add(-time.Minute).UTC().Format(time.RFC3339Nano), Used: false}
	rawExpired, _ := json.Marshal(expired)
	if err := os.WriteFile(pairingPath, rawExpired, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("expired pairing err = %v", err)
	}
	raw, _ := os.ReadFile(pairingPath)
	var after pairingState
	_ = json.Unmarshal(raw, &after)
	if after.Used {
		t.Fatal("expired pairing marked used")
	}
	// Device limit is checked before consuming the code.
	fresh, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	// Fill the active-device cap directly without 200 atomic file writes.
	for i := 0; i < 200; i++ {
		d := modelDeviceStub(i)
		env.st.devices[d.ID] = &d
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, fresh.Code, "phone"); !errors.Is(err, ErrLimit) {
		t.Fatalf("device limit err = %v", err)
	}
	raw, _ = os.ReadFile(pairingPath)
	after = pairingState{}
	_ = json.Unmarshal(raw, &after)
	if after.Used {
		t.Fatal("limit rejection consumed pairing code")
	}
}

func modelDeviceStub(i int) model.Device {
	return model.Device{ID: fmt.Sprintf("dev-%03d", i), Name: "d", TokenHash: fmt.Sprintf("hash-%03d", i), CreatedAt: nowUTC()}
}

func hashHex(code string) string {
	sum := sha256.Sum256([]byte(code))
	return hex.EncodeToString(sum[:])
}

func TestPairingRejectsTrailingDataAndQRRepairs(t *testing.T) {
	for _, tc := range []struct {
		name   string
		suffix string
	}{
		{"second object", `{"extra":true}`},
		{"garbage", `garbage`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env := newTestStoreEnv(t, nil)
			out, err := GeneratePairing(env.dir)
			if err != nil {
				t.Fatal(err)
			}
			pairingPath := filepath.Join(env.dir, "pairing.json")
			raw, err := os.ReadFile(pairingPath)
			if err != nil {
				t.Fatal(err)
			}
			var st pairingState
			if err := json.Unmarshal(raw, &st); err != nil {
				t.Fatal(err)
			}
			base, err := json.Marshal(st)
			if err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(pairingPath, append(base, []byte(tc.suffix)...), 0o600); err != nil {
				t.Fatal(err)
			}
			if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone"); !errors.Is(err, ErrInvalidPairing) {
				t.Fatalf("trailing pairing accepted: %v", err)
			}
			raw, err = os.ReadFile(pairingPath)
			if err != nil {
				t.Fatal(err)
			}
			st = pairingState{}
			if err := json.NewDecoder(strings.NewReader(string(raw))).Decode(&st); err != nil {
				t.Fatal(err)
			}
			if st.Used {
				t.Fatal("trailing pairing marked used")
			}
			fresh, err := GeneratePairing(env.dir)
			if err != nil {
				t.Fatalf("qr did not rewrite corrupt pairing file: %v", err)
			}
			if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, fresh.Code, "phone"); err != nil {
				t.Fatalf("repaired pairing consume err = %v", err)
			}
		})
	}
}

func TestPairingConcurrentPairAndQR(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	out, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	// Two concurrent pair attempts with the same code: exactly one succeeds.
	var wg sync.WaitGroup
	results := make([]error, 2)
	for i := 0; i < 2; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, _, results[i] = env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone")
		}(i)
	}
	wg.Wait()
	success, invalid := 0, 0
	for _, err := range results {
		if err == nil {
			success++
		} else if errors.Is(err, ErrInvalidPairing) {
			invalid++
		}
	}
	if success != 1 || invalid != 1 {
		t.Fatalf("concurrent pair results = %v", results)
	}
	// Concurrent qr processes serialize; the last fresh code is usable and
	// pairing.json remains a complete JSON record.
	oldCode, _ := GeneratePairing(env.dir)
	var qrWG sync.WaitGroup
	codes := make([]string, 2)
	for i := 0; i < 2; i++ {
		qrWG.Add(1)
		go func(i int) {
			defer qrWG.Done()
			o, err := GeneratePairing(env.dir)
			if err == nil {
				codes[i] = o.Code
			}
		}(i)
	}
	qrWG.Wait()
	raw, err := os.ReadFile(filepath.Join(env.dir, "pairing.json"))
	if err != nil {
		t.Fatal(err)
	}
	var st pairingState
	if err := json.Unmarshal(raw, &st); err != nil {
		t.Fatalf("pairing.json torn after concurrent qr: %v", err)
	}
	if st.Used {
		t.Fatal("fresh pairing unexpectedly marked used")
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, oldCode.Code, "old"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("old code accepted after fresh qr: %v", err)
	}
	used := false
	for _, code := range codes {
		if code == "" {
			continue
		}
		if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, code, "new"); err == nil {
			used = true
		}
	}
	if !used {
		t.Fatal("no concurrent fresh qr code was accepted")
	}
}

func TestPairingCrashAfterConsumeFailsClosed(t *testing.T) {
	env := newTestStoreEnv(t, nil)
	out, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	env.st.testHook = func(stage string) error {
		if stage == "before_devices_write" {
			return errors.New("injected devices commit crash")
		}
		return nil
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone"); err == nil {
		t.Fatal("injected devices write failure was ignored")
	}
	env.st.testHook = nil
	if len(env.st.devices) != 0 {
		t.Fatalf("device committed in memory after failed commit: %d", len(env.st.devices))
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, out.Code, "phone"); !errors.Is(err, ErrInvalidPairing) {
		t.Fatalf("consumed code was reusable after crash: %v", err)
	}
	if _, err := os.Stat(filepath.Join(env.dir, "devices.json")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("devices.json unexpectedly exists: %v", err)
	}
	fresh, err := GeneratePairing(env.dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := env.st.ConsumePairing(env.cfg.NodeID, fresh.Code, "phone"); err != nil {
		t.Fatalf("fresh qr after fail-closed crash err = %v", err)
	}
}
