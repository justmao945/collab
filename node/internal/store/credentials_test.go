package store

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func openCredentialTestStore(t *testing.T, dataDir string) *Store {
	t.Helper()
	st, err := Open(dataDir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	return st
}

func TestProviderCredentialEncryptedRoundtripReopenDelete(t *testing.T) {
	dir := t.TempDir()
	keyPath := filepath.Join(dir, credentialsKeyFileName)
	st := openCredentialTestStore(t, dir)

	if _, err := os.Stat(keyPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("credentials.key created before any credential was saved: %v", err)
	}
	if ids, err := st.ProviderCredentialIDs(); err != nil || len(ids) != 0 {
		t.Fatalf("initial credential ids = %v err=%v", ids, err)
	}

	const (
		kimiSecret     = "kimi-local-secret-value-928374"
		kimiNewSecret  = "kimi-rotated-secret-value-5511"
		opencodeSecret = "opencode-local-secret-value-4477"
	)
	if err := st.SetProviderCredential("kimi-code", kimiSecret); err != nil {
		t.Fatalf("set kimi credential: %v", err)
	}
	info, err := os.Stat(keyPath)
	if err != nil {
		t.Fatalf("stat credentials.key: %v", err)
	}
	if info.Mode().Perm() != 0o600 || info.Size() != credentialsKeySize {
		t.Fatalf("credentials.key mode=%o size=%d", info.Mode().Perm(), info.Size())
	}
	keyBytes, err := os.ReadFile(keyPath)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(keyBytes, []byte(kimiSecret)) {
		t.Fatal("encryption key file contains provider plaintext")
	}
	matches, err := filepath.Glob(filepath.Join(dir, credentialsTempPrefix+"*"))
	if err != nil || len(matches) != 0 {
		t.Fatalf("leftover credential key temp files: %v err=%v", matches, err)
	}

	got, err := st.ProviderCredential("kimi-code")
	if err != nil || got != kimiSecret {
		t.Fatalf("roundtrip credential = %q err=%v", got, err)
	}
	var nonce, ciphertext []byte
	if err := st.db.QueryRow(`SELECT nonce, ciphertext FROM provider_credentials WHERE provider_id = ?`, "kimi-code").
		Scan(&nonce, &ciphertext); err != nil {
		t.Fatal(err)
	}
	if len(nonce) != 12 || len(ciphertext) == 0 {
		t.Fatalf("stored nonce len=%d ciphertext len=%d", len(nonce), len(ciphertext))
	}
	if bytes.Contains(ciphertext, []byte(kimiSecret)) {
		t.Fatal("stored ciphertext contains provider plaintext")
	}
	if _, err := st.ProviderCredential("opencode-go"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("unset credential err = %v", err)
	}

	if err := st.SetProviderCredential("kimi-code", kimiNewSecret); err != nil {
		t.Fatalf("rotate kimi credential: %v", err)
	}
	if err := st.SetProviderCredential("opencode-go", opencodeSecret); err != nil {
		t.Fatalf("set opencode credential: %v", err)
	}
	ids, err := st.ProviderCredentialIDs()
	if err != nil || len(ids) != 2 || !ids["kimi-code"] || !ids["opencode-go"] {
		t.Fatalf("credential ids = %v err=%v", ids, err)
	}
	if got, err := st.ProviderCredential("kimi-code"); err != nil || got != kimiNewSecret {
		t.Fatalf("rotated credential = %q err=%v", got, err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}

	// Plaintext must never reach SQLite database/WAL files.
	for _, name := range []string{"collab.db", "collab.db-wal", "collab.db-shm"} {
		data, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			continue
		}
		for _, secret := range []string{kimiSecret, kimiNewSecret, opencodeSecret} {
			if bytes.Contains(data, []byte(secret)) {
				t.Fatalf("%s contains provider plaintext %q", name, secret)
			}
		}
	}

	st = openCredentialTestStore(t, dir)
	defer func() { _ = st.Close() }()
	if got, err := st.ProviderCredential("kimi-code"); err != nil || got != kimiNewSecret {
		t.Fatalf("reopened kimi credential = %q err=%v", got, err)
	}
	if got, err := st.ProviderCredential("opencode-go"); err != nil || got != opencodeSecret {
		t.Fatalf("reopened opencode credential = %q err=%v", got, err)
	}
	deleted, err := st.DeleteProviderCredential("kimi-code")
	if err != nil || !deleted {
		t.Fatalf("delete kimi credential = %v err=%v", deleted, err)
	}
	if _, err := st.ProviderCredential("kimi-code"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("deleted credential err = %v", err)
	}
	deleted, err = st.DeleteProviderCredential("kimi-code")
	if err != nil || deleted {
		t.Fatalf("repeat delete = %v err=%v", deleted, err)
	}
	ids, err = st.ProviderCredentialIDs()
	if err != nil || len(ids) != 1 || !ids["opencode-go"] {
		t.Fatalf("ids after delete = %v err=%v", ids, err)
	}
}

func TestProviderCredentialKeyMissingWrongAndInvalidAreSafeErrors(t *testing.T) {
	dir := t.TempDir()
	keyPath := filepath.Join(dir, credentialsKeyFileName)
	const originalSecret = "original-provider-secret-value"
	const replacementSecret = "replacement-provider-secret-value"

	st := openCredentialTestStore(t, dir)
	if err := st.SetProviderCredential("kimi-code", originalSecret); err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	originalKey, err := os.ReadFile(keyPath)
	if err != nil {
		t.Fatal(err)
	}

	// Missing key with existing ciphertext: explicit error and no overwrite.
	backupKeyPath := keyPath + ".backup"
	if err := os.Rename(keyPath, backupKeyPath); err != nil {
		t.Fatal(err)
	}
	st = openCredentialTestStore(t, dir)
	_, err = st.ProviderCredential("kimi-code")
	if !errors.Is(err, ErrCredentialsKeyMissing) || strings.Contains(err.Error(), originalSecret) {
		t.Fatalf("missing key read err = %v", err)
	}
	for _, providerID := range []string{"kimi-code", "opencode-go"} {
		if err := st.SetProviderCredential(providerID, replacementSecret); !errors.Is(err, ErrCredentialsKeyMissing) {
			t.Fatalf("missing key save %s err = %v", providerID, err)
		}
	}
	if _, err := os.Stat(keyPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("save recreated missing key while ciphertext existed: %v", err)
	}
	ids, err := st.ProviderCredentialIDs()
	if err != nil || !ids["kimi-code"] || len(ids) != 1 {
		t.Fatalf("ids with missing key = %v err=%v", ids, err)
	}
	// Clearing does not require the encryption key.
	if deleted, err := st.DeleteProviderCredential("opencode-go"); err != nil || deleted {
		t.Fatalf("delete absent with missing key = %v err=%v", deleted, err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(backupKeyPath, keyPath); err != nil {
		t.Fatal(err)
	}
	st = openCredentialTestStore(t, dir)
	defer func() { _ = st.Close() }()
	if got, err := st.ProviderCredential("kimi-code"); err != nil || got != originalSecret {
		t.Fatalf("restored key credential = %q err=%v", got, err)
	}

	// Wrong 32-byte key: explicit decryption error and no overwrite.
	wrongKey := bytes.Repeat([]byte{0x5a}, credentialsKeySize)
	if err := os.WriteFile(keyPath, wrongKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := st.ProviderCredential("kimi-code"); !errors.Is(err, ErrCredentialDecrypt) {
		t.Fatalf("wrong key read err = %v", err)
	}
	for _, providerID := range []string{"kimi-code", "opencode-go"} {
		err := st.SetProviderCredential(providerID, replacementSecret)
		if !errors.Is(err, ErrCredentialDecrypt) || strings.Contains(err.Error(), replacementSecret) {
			t.Fatalf("wrong key save %s err = %v", providerID, err)
		}
	}
	if err := os.WriteFile(keyPath, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := st.ProviderCredential("kimi-code"); err != nil || got != originalSecret {
		t.Fatalf("credential after rejected overwrite = %q err=%v", got, err)
	}

	// Invalid key length.
	if err := os.WriteFile(keyPath, originalKey[:credentialsKeySize-1], 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := st.ProviderCredential("kimi-code"); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("short key read err = %v", err)
	}
	if err := st.SetProviderCredential("kimi-code", replacementSecret); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("short key save err = %v", err)
	}

	// Mode other than exactly 0600 is rejected and never auto-chmodded.
	if err := os.WriteFile(keyPath, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(keyPath, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := st.ProviderCredential("kimi-code"); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("0644 key read err = %v", err)
	}
	if err := st.SetProviderCredential("kimi-code", replacementSecret); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("0644 key save err = %v", err)
	}
	info, err := os.Stat(keyPath)
	if err != nil || info.Mode().Perm() != 0o644 {
		t.Fatalf("rejected 0644 credentials.key mode changed to %v (err=%v)", info, err)
	}
	if err := os.Chmod(keyPath, 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := st.ProviderCredential("kimi-code"); err != nil || got != originalSecret {
		t.Fatalf("0600 key credential = %q err=%v", got, err)
	}

	// Symlink at credentials.key is rejected without following it.
	if err := os.Remove(keyPath); err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(t.TempDir(), "outside.key")
	if err := os.WriteFile(target, originalKey, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, keyPath); err != nil {
		t.Fatal(err)
	}
	if _, err := st.ProviderCredential("kimi-code"); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("symlink key read err = %v", err)
	}
	if err := st.SetProviderCredential("opencode-go", replacementSecret); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("symlink key save err = %v", err)
	}
}

func TestProviderCredentialCreationRejectsUnsafePathAndInvalidInput(t *testing.T) {
	dir := t.TempDir()
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	keyPath := filepath.Join(dir, credentialsKeyFileName)
	target := filepath.Join(t.TempDir(), "outside.key")
	targetBytes := bytes.Repeat([]byte{0x11}, credentialsKeySize)
	if err := os.WriteFile(target, targetBytes, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(target, keyPath); err != nil {
		t.Fatal(err)
	}

	st := openCredentialTestStore(t, dir)
	defer func() { _ = st.Close() }()
	if err := st.SetProviderCredential("kimi-code", "first-secret"); !errors.Is(err, ErrCredentialsKeyInvalid) {
		t.Fatalf("save through symlink err = %v", err)
	}
	after, err := os.ReadFile(target)
	if err != nil || !bytes.Equal(after, targetBytes) {
		t.Fatalf("symlink target modified: data=%x err=%v", after, err)
	}
	if err := st.SetProviderCredential("kimi-code", ""); !errors.Is(err, ErrInvalidCredential) {
		t.Fatalf("empty credential err = %v", err)
	}
	if err := st.SetProviderCredential("kimi-code", strings.Repeat("k", maxProviderCredentialBytes+1)); !errors.Is(err, ErrInvalidCredential) {
		t.Fatalf("oversize credential err = %v", err)
	}
	if err := os.Remove(keyPath); err != nil {
		t.Fatal(err)
	}
	if err := st.SetProviderCredential("kimi-code", "first-secret"); err != nil {
		t.Fatalf("save after removing symlink: %v", err)
	}
	info, err := os.Stat(keyPath)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm() != 0o600 || info.Size() != credentialsKeySize {
		t.Fatalf("created key info=%v err=%v", info, err)
	}
}
