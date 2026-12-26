package tlsutil

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"time"

	"collab/server/internal/config"
)

// Result holds the loaded TLS certificate and its public pin metadata.
type Result struct {
	Certificate tls.Certificate
	Leaf        *x509.Certificate
	Info        Info
}

// Info is safe to show in the admin UI and QR pairing payload.
type Info struct {
	SPKI        string   `json:"spki"`
	Fingerprint string   `json:"fingerprint"`
	DNSNames    []string `json:"dnsNames"`
	IPs         []string `json:"ips"`
	NotBefore   string   `json:"notBefore"`
	NotAfter    string   `json:"notAfter"`
	SelfSigned  bool     `json:"selfSigned"`
}

// SPKIPin returns standard base64 of SHA-256 over the leaf SPKI DER.
func SPKIPin(leaf *x509.Certificate) (string, error) {
	der, err := x509.MarshalPKIXPublicKey(leaf.PublicKey)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(der)
	return base64.StdEncoding.EncodeToString(sum[:]), nil
}

// LoadOrCreate loads configured certificate material or creates/loads a
// persistent self-signed certificate under dataDir/tls.
func LoadOrCreate(cfg *config.Config) (*Result, error) {
	var cert tls.Certificate
	selfSigned := false
	if cfg.TLS.CertFile != "" {
		loaded, err := tls.LoadX509KeyPair(cfg.TLS.CertFile, cfg.TLS.KeyFile)
		if err != nil {
			return nil, fmt.Errorf("load configured TLS certificate: %w", err)
		}
		cert = loaded
	} else {
		var err error
		cert, selfSigned, err = loadOrCreateSelfSigned(cfg)
		if err != nil {
			return nil, err
		}
	}

	if len(cert.Certificate) == 0 {
		return nil, errors.New("TLS certificate contains no leaf")
	}
	leaf, err := x509.ParseCertificate(cert.Certificate[0])
	if err != nil {
		return nil, fmt.Errorf("parse TLS leaf: %w", err)
	}
	now := time.Now()
	if now.Before(leaf.NotBefore) {
		return nil, fmt.Errorf("TLS certificate is not valid before %s", leaf.NotBefore.Format(time.RFC3339))
	}
	if now.After(leaf.NotAfter) {
		return nil, fmt.Errorf("TLS certificate expired at %s", leaf.NotAfter.Format(time.RFC3339))
	}
	if cfg.TLS.CertFile != "" {
		if u, err := url.Parse(cfg.PublicOrigin); err == nil {
			if host := u.Hostname(); host != "" {
				if err := leaf.VerifyHostname(host); err != nil {
					return nil, fmt.Errorf("configured TLS certificate does not cover publicOrigin host %q: %w", host, err)
				}
			}
		}
	}
	spki, err := SPKIPin(leaf)
	if err != nil {
		return nil, fmt.Errorf("compute SPKI pin: %w", err)
	}
	fp := sha256.Sum256(leaf.Raw)
	ips := make([]string, 0, len(leaf.IPAddresses))
	for _, ip := range leaf.IPAddresses {
		ips = append(ips, ip.String())
	}
	sort.Strings(ips)
	dns := append([]string(nil), leaf.DNSNames...)
	sort.Strings(dns)
	return &Result{
		Certificate: cert,
		Leaf:        leaf,
		Info: Info{
			SPKI:        spki,
			Fingerprint: hex.EncodeToString(fp[:]),
			DNSNames:    dns,
			IPs:         ips,
			NotBefore:   leaf.NotBefore.UTC().Format(time.RFC3339),
			NotAfter:    leaf.NotAfter.UTC().Format(time.RFC3339),
			SelfSigned:  selfSigned,
		},
	}, nil
}

func loadOrCreateSelfSigned(cfg *config.Config) (tls.Certificate, bool, error) {
	dir := filepath.Join(cfg.DataDir, "tls")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return tls.Certificate{}, false, fmt.Errorf("create tls dir: %w", err)
	}
	certPath := filepath.Join(dir, "cert.pem")
	keyPath := filepath.Join(dir, "key.pem")

	if loaded, err := tls.LoadX509KeyPair(certPath, keyPath); err == nil {
		if leaf, err := x509.ParseCertificate(loaded.Certificate[0]); err == nil && certUsable(leaf, cfg) {
			return loaded, true, nil
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		// Corrupt or mismatched persistent material is replaced rather than
		// leaving the server unable to start.
	}

	certPEM, keyPEM, err := generateSelfSigned(cfg)
	if err != nil {
		return tls.Certificate{}, false, err
	}
	if err := atomicWriteFile(certPath, certPEM, 0o644); err != nil {
		return tls.Certificate{}, false, fmt.Errorf("write TLS certificate: %w", err)
	}
	if err := atomicWriteFile(keyPath, keyPEM, 0o600); err != nil {
		return tls.Certificate{}, false, fmt.Errorf("write TLS key: %w", err)
	}
	loaded, err := tls.LoadX509KeyPair(certPath, keyPath)
	if err != nil {
		return tls.Certificate{}, false, fmt.Errorf("reload generated TLS certificate: %w", err)
	}
	return loaded, true, nil
}

func certUsable(leaf *x509.Certificate, cfg *config.Config) bool {
	now := time.Now()
	if now.Before(leaf.NotBefore) || leaf.NotAfter.Before(now.Add(24*time.Hour)) {
		return false
	}
	wantDNS := cfg.CertificateDNSNames()
	haveDNS := map[string]bool{}
	for _, d := range leaf.DNSNames {
		haveDNS[d] = true
	}
	for _, d := range wantDNS {
		if !haveDNS[d] {
			return false
		}
	}
	wantIPs := cfg.CertificateIPs()
	haveIPs := map[string]bool{}
	for _, ip := range leaf.IPAddresses {
		haveIPs[ip.String()] = true
	}
	for _, ip := range wantIPs {
		if !haveIPs[ip.String()] {
			return false
		}
	}
	return true
}

func generateSelfSigned(cfg *config.Config) ([]byte, []byte, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, fmt.Errorf("generate TLS key: %w", err)
	}
	serialLimit := new(big.Int).Lsh(big.NewInt(1), 128)
	serial, err := rand.Int(rand.Reader, serialLimit)
	if err != nil {
		return nil, nil, fmt.Errorf("generate certificate serial: %w", err)
	}
	now := time.Now()
	cn := cfg.Name
	if len(cn) > 64 {
		cn = cn[:64]
	}
	tmpl := &x509.Certificate{
		SerialNumber:          serial,
		Subject:               pkix.Name{CommonName: cn, Organization: []string{"collab"}},
		NotBefore:             now.Add(-1 * time.Hour).UTC(),
		NotAfter:              now.AddDate(10, 0, 0).UTC(),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
		DNSNames:              cfg.CertificateDNSNames(),
		IPAddresses:           cfg.CertificateIPs(),
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		return nil, nil, fmt.Errorf("create self-signed certificate: %w", err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, nil, fmt.Errorf("marshal TLS key: %w", err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	return certPEM, keyPEM, nil
}

func atomicWriteFile(path string, data []byte, perm os.FileMode) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if err := tmp.Chmod(perm); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, path)
}
