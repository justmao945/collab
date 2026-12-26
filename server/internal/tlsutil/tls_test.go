package tlsutil

import (
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"collab/server/internal/config"
)

func testConfig(t *testing.T, dataDir, origin, listen string) *config.Config {
	t.Helper()
	return &config.Config{
		Name:         "collab-test",
		Listen:       listen,
		PublicOrigin: origin,
		DataDir:      dataDir,
	}
}

func TestGeneratesPersistentSelfSignedCertWithSANs(t *testing.T) {
	dir := t.TempDir()
	cfg := testConfig(t, dir, "https://192.168.1.20:7443", "0.0.0.0:7443")

	res, err := LoadOrCreate(cfg)
	if err != nil {
		t.Fatalf("LoadOrCreate: %v", err)
	}
	if !res.Info.SelfSigned {
		t.Fatal("expected self-signed")
	}
	if err := res.Leaf.VerifyHostname("192.168.1.20"); err != nil {
		t.Fatalf("LAN IP not covered: %v", err)
	}
	if err := res.Leaf.VerifyHostname("localhost"); err != nil {
		t.Fatalf("localhost not covered: %v", err)
	}
	if err := res.Leaf.VerifyHostname("127.0.0.1"); err != nil {
		t.Fatalf("loopback not covered: %v", err)
	}
	// SPKI pin must equal sha256(SubjectPublicKeyInfo) base64.
	der, err := x509.MarshalPKIXPublicKey(res.Leaf.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256(der)
	want := base64.StdEncoding.EncodeToString(sum[:])
	if res.Info.SPKI != want {
		t.Fatalf("SPKI = %q want %q", res.Info.SPKI, want)
	}

	// A second load must reuse the persistent certificate.
	again, err := LoadOrCreate(cfg)
	if err != nil {
		t.Fatalf("second LoadOrCreate: %v", err)
	}
	if again.Info.SPKI != res.Info.SPKI {
		t.Fatal("certificate was not persistent across reloads")
	}
	info, err := os.Stat(filepath.Join(dir, "tls", "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("key permissions = %o", info.Mode().Perm())
	}
}

func TestRegeneratesWhenOriginSANChanges(t *testing.T) {
	dir := t.TempDir()
	first, err := LoadOrCreate(testConfig(t, dir, "https://192.168.1.20:7443", "0.0.0.0:7443"))
	if err != nil {
		t.Fatal(err)
	}
	second, err := LoadOrCreate(testConfig(t, dir, "https://collab.example.test:7443", "0.0.0.0:7443"))
	if err != nil {
		t.Fatal(err)
	}
	if first.Info.SPKI == second.Info.SPKI {
		t.Fatal("certificate should be regenerated for new DNS SAN")
	}
	if err := second.Leaf.VerifyHostname("collab.example.test"); err != nil {
		t.Fatalf("new SAN missing: %v", err)
	}
}

func TestLoadsConfiguredCertificate(t *testing.T) {
	dir := t.TempDir()
	cfg := testConfig(t, dir, "https://localhost:7443", "127.0.0.1:7443")
	res, err := LoadOrCreate(cfg)
	if err != nil {
		t.Fatal(err)
	}
	cfg.TLS.CertFile = filepath.Join(dir, "tls", "cert.pem")
	cfg.TLS.KeyFile = filepath.Join(dir, "tls", "key.pem")
	configured, err := LoadOrCreate(cfg)
	if err != nil {
		t.Fatalf("configured load: %v", err)
	}
	if configured.Info.SPKI != res.Info.SPKI {
		t.Fatal("configured SPKI mismatch")
	}
	if configured.Info.SelfSigned {
		t.Fatal("configured certificate should not be labelled generated self-signed")
	}
	if !strings.Contains(strings.Join(configured.Info.IPs, ","), "127.0.0.1") {
		t.Fatalf("IP SANs missing: %v", configured.Info.IPs)
	}
}
