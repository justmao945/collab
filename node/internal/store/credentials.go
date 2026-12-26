package store

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// Provider API keys are encrypted at rest in SQLite with AES-GCM. The random
// 32-byte encryption key lives only in dataDir/credentials.key (mode 0600), a
// runtime secret that is never stored in the database, returned by an API, or
// logged. Backing up or moving collab.db requires credentials.key alongside it
// to restore saved credentials; without the matching key, credentials cannot
// be decrypted and must be re-entered through Node Config on the mobile app.
const (
	credentialsKeyFileName       = "credentials.key"
	credentialsKeySize           = 32
	maxProviderCredentialBytes   = 8192
	credentialAADPrefix          = "collab-provider-credential:v1:"
	credentialsTempPrefix        = ".credentials.key."
	credentialsKeyFilePermission = 0o600
)

var (
	// ErrInvalidCredential means a provider ID or API key is empty or too large.
	ErrInvalidCredential = errors.New("invalid provider credential")
	// ErrCredentialsKeyMissing means credentials.key does not exist while
	// encrypted provider credentials do.
	ErrCredentialsKeyMissing = errors.New("provider credential encryption key is missing")
	// ErrCredentialsKeyInvalid means credentials.key is not a safe regular file
	// with mode 0600 containing exactly 32 bytes.
	ErrCredentialsKeyInvalid = errors.New("provider credential encryption key is invalid")
	// ErrCredentialDecrypt means AES-GCM authentication failed, typically
	// because credentials.key does not match the stored ciphertext.
	ErrCredentialDecrypt = errors.New("provider credential could not be decrypted")
)

// SetProviderCredential encrypts and stores (or replaces) one provider API key.
// When no key file exists yet, a random key file is created atomically with
// mode 0600. Existing ciphertext is verified with the current key file before
// any write so a wrong key never silently overwrites credentials.
func (s *Store) SetProviderCredential(providerID, apiKey string) error {
	if strings.TrimSpace(providerID) == "" || apiKey == "" || len(apiKey) > maxProviderCredentialBytes {
		return ErrInvalidCredential
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	var existingProvider string
	var existingNonce, existingCipher []byte
	err := s.db.QueryRow(`SELECT provider_id, nonce, ciphertext FROM provider_credentials LIMIT 1`).
		Scan(&existingProvider, &existingNonce, &existingCipher)
	hasRows := err == nil
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	key, err := s.loadOrCreateCredentialKeyLocked(hasRows)
	if err != nil {
		return err
	}
	if hasRows {
		if _, err := decryptProviderCredential(key, existingProvider, existingNonce, existingCipher); err != nil {
			return err
		}
	}
	nonce, ciphertext, err := encryptProviderCredential(key, providerID, apiKey)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(`INSERT INTO provider_credentials(provider_id, nonce, ciphertext, updated_at) VALUES(?,?,?,?)
		ON CONFLICT(provider_id) DO UPDATE SET nonce=excluded.nonce, ciphertext=excluded.ciphertext, updated_at=excluded.updated_at`,
		providerID, nonce, ciphertext, nowUTC())
	return err
}

// ProviderCredential decrypts and returns the local API key for one provider.
// It returns ErrNotFound when no credential is stored, and explicit safe key or
// decryption errors when the runtime key file is missing, invalid, or wrong.
func (s *Store) ProviderCredential(providerID string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var nonce, ciphertext []byte
	err := s.db.QueryRow(`SELECT nonce, ciphertext FROM provider_credentials WHERE provider_id = ?`, providerID).
		Scan(&nonce, &ciphertext)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", err
	}
	key, err := s.readCredentialKeyLocked()
	if err != nil {
		return "", err
	}
	return decryptProviderCredential(key, providerID, nonce, ciphertext)
}

// ProviderCredentialIDs returns the set of provider IDs with a stored local
// credential. Status is row-based so it never needs to expose or decrypt keys.
func (s *Store) ProviderCredentialIDs() (map[string]bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`SELECT provider_id FROM provider_credentials`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]bool{}
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out[id] = true
	}
	return out, rows.Err()
}

// DeleteProviderCredential removes a local provider credential. It reports
// whether a stored row existed and works without the encryption key file.
func (s *Store) DeleteProviderCredential(providerID string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	res, err := s.db.Exec(`DELETE FROM provider_credentials WHERE provider_id = ?`, providerID)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return false, err
	}
	return n > 0, nil
}

func (s *Store) credentialKeyPath() string {
	return filepath.Join(s.dataDir, credentialsKeyFileName)
}

func (s *Store) readCredentialKeyLocked() ([]byte, error) {
	return readCredentialKeyFile(s.credentialKeyPath())
}

func (s *Store) loadOrCreateCredentialKeyLocked(hasRows bool) ([]byte, error) {
	key, err := s.readCredentialKeyLocked()
	if err == nil {
		return key, nil
	}
	if !errors.Is(err, ErrCredentialsKeyMissing) {
		return nil, err
	}
	if hasRows {
		return nil, err
	}
	return createCredentialKeyFile(s.dataDir)
}

func readCredentialKeyFile(path string) ([]byte, error) {
	fd, err := syscall.Open(path, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, 0)
	if err != nil {
		switch {
		case errors.Is(err, syscall.ENOENT):
			return nil, ErrCredentialsKeyMissing
		case errors.Is(err, syscall.ELOOP):
			return nil, fmt.Errorf("%w: credentials.key must not be a symlink", ErrCredentialsKeyInvalid)
		default:
			return nil, fmt.Errorf("%w: open credentials.key: %v", ErrCredentialsKeyInvalid, err)
		}
	}
	f := os.NewFile(uintptr(fd), path)
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, fmt.Errorf("%w: stat credentials.key: %v", ErrCredentialsKeyInvalid, err)
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("%w: credentials.key is not a regular file", ErrCredentialsKeyInvalid)
	}
	if info.Mode() != credentialsKeyFilePermission {
		return nil, fmt.Errorf("%w: credentials.key mode must be exactly 0600 (found %v)", ErrCredentialsKeyInvalid, info.Mode())
	}
	data, err := io.ReadAll(io.LimitReader(f, credentialsKeySize+1))
	if err != nil {
		return nil, fmt.Errorf("%w: read credentials.key: %v", ErrCredentialsKeyInvalid, err)
	}
	if len(data) != credentialsKeySize {
		return nil, fmt.Errorf("%w: credentials.key must contain exactly %d bytes", ErrCredentialsKeyInvalid, credentialsKeySize)
	}
	return data, nil
}

func createCredentialKeyFile(dataDir string) ([]byte, error) {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create credential key directory: %w", err)
	}
	key := make([]byte, credentialsKeySize)
	if _, err := rand.Read(key); err != nil {
		return nil, fmt.Errorf("generate credential encryption key: %w", err)
	}
	var suffix [8]byte
	if _, err := rand.Read(suffix[:]); err != nil {
		return nil, fmt.Errorf("generate credential key temp name: %w", err)
	}
	tmpPath := filepath.Join(dataDir, credentialsTempPrefix+hex.EncodeToString(suffix[:])+".tmp")
	fd, err := syscall.Open(tmpPath, syscall.O_WRONLY|syscall.O_CREAT|syscall.O_EXCL|syscall.O_NOFOLLOW|syscall.O_CLOEXEC, credentialsKeyFilePermission)
	if err != nil {
		return nil, fmt.Errorf("create credential key temp file: %w", err)
	}
	f := os.NewFile(uintptr(fd), tmpPath)
	cleanup := true
	defer func() {
		_ = f.Close()
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()
	if err := f.Chmod(credentialsKeyFilePermission); err != nil {
		return nil, fmt.Errorf("chmod credential key temp file: %w", err)
	}
	if n, err := f.Write(key); err != nil || n != len(key) {
		if err == nil {
			err = io.ErrShortWrite
		}
		return nil, fmt.Errorf("write credential key temp file: %w", err)
	}
	if err := f.Sync(); err != nil {
		return nil, fmt.Errorf("sync credential key temp file: %w", err)
	}
	if err := f.Close(); err != nil {
		return nil, fmt.Errorf("close credential key temp file: %w", err)
	}

	finalPath := filepath.Join(dataDir, credentialsKeyFileName)
	linkErr := os.Link(tmpPath, finalPath)
	_ = os.Remove(tmpPath)
	cleanup = false
	if linkErr == nil {
		syncDir(dataDir)
		return key, nil
	}
	if errors.Is(linkErr, os.ErrExist) {
		// Another creator won the race; read and validate its complete key.
		return readCredentialKeyFile(finalPath)
	}
	return nil, fmt.Errorf("install credential encryption key: %w", linkErr)
}

func syncDir(path string) {
	dir, err := os.Open(path)
	if err != nil {
		return
	}
	_ = dir.Sync()
	_ = dir.Close()
}

func encryptProviderCredential(key []byte, providerID, apiKey string) (nonce, ciphertext []byte, err error) {
	gcm, err := credentialGCM(key)
	if err != nil {
		return nil, nil, err
	}
	nonce = make([]byte, gcm.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return nil, nil, fmt.Errorf("generate credential nonce: %w", err)
	}
	aad := []byte(credentialAADPrefix + providerID)
	ciphertext = gcm.Seal(nil, nonce, []byte(apiKey), aad)
	return nonce, ciphertext, nil
}

func decryptProviderCredential(key []byte, providerID string, nonce, ciphertext []byte) (string, error) {
	gcm, err := credentialGCM(key)
	if err != nil {
		return "", err
	}
	if len(nonce) != gcm.NonceSize() || len(ciphertext) < gcm.Overhead() {
		return "", ErrCredentialDecrypt
	}
	aad := []byte(credentialAADPrefix + providerID)
	plaintext, err := gcm.Open(nil, nonce, ciphertext, aad)
	if err != nil {
		return "", ErrCredentialDecrypt
	}
	return string(plaintext), nil
}

func credentialGCM(key []byte) (cipher.AEAD, error) {
	if len(key) != credentialsKeySize {
		return nil, ErrCredentialsKeyInvalid
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, ErrCredentialsKeyInvalid
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, ErrCredentialsKeyInvalid
	}
	return gcm, nil
}
