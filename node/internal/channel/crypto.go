package channel

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"errors"
	"fmt"
)

// Sizes and HKDF context strings defined by Collab sealed channel v1.
const (
	KeySize            = 32
	ChallengeNonceSize = 16
	ClientNonceSize    = 16
	SaltSize           = 32
	FrameNonceSize     = 12
	RegisterNonceSize  = 12
	MACSize            = 32

	AccessKeyInfo = "collab/channel-access"
	ChannelInfo   = "collab/channel/v1"
	RegisterInfo  = "collab/relay-register/v1"
)

// RandomBytes returns n cryptographically random bytes.
func RandomBytes(n int) ([]byte, error) {
	if n < 0 {
		return nil, errors.New("channel: negative random size")
	}
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return nil, fmt.Errorf("channel: random: %w", err)
	}
	return b, nil
}

// DeriveAccessKey returns HMAC-SHA256(key, "collab/channel-access").
func DeriveAccessKey(key []byte) ([]byte, error) {
	if len(key) != KeySize {
		return nil, errors.New("channel: key must be 32 bytes")
	}
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte(AccessKeyInfo))
	return mac.Sum(nil), nil
}

// HelloMAC returns HMAC-SHA256(accessKey, nonce || clientNonce).
func HelloMAC(accessKey, nonce, clientNonce []byte) ([]byte, error) {
	if len(accessKey) != MACSize {
		return nil, errors.New("channel: access key must be 32 bytes")
	}
	mac := hmac.New(sha256.New, accessKey)
	mac.Write(nonce)
	mac.Write(clientNonce)
	return mac.Sum(nil), nil
}

// DeriveConnKey runs RFC 5869 HKDF-SHA256 with IKM=key, salt=saltA||saltN and
// info "collab/channel/v1", returning 32 bytes.
func DeriveConnKey(key, saltA, saltN []byte) ([]byte, error) {
	if len(key) != KeySize {
		return nil, errors.New("channel: key must be 32 bytes")
	}
	if len(saltA) != SaltSize || len(saltN) != SaltSize {
		return nil, errors.New("channel: salts must each be 32 bytes")
	}
	salt := make([]byte, 0, len(saltA)+len(saltN))
	salt = append(salt, saltA...)
	salt = append(salt, saltN...)
	return hkdf.Key(sha256.New, key, salt, ChannelInfo, KeySize)
}

// DeriveRegKey runs RFC 5869 HKDF-SHA256 with IKM=relaySecret,
// salt=challenge nonce and info "collab/relay-register/v1".
func DeriveRegKey(secret, challengeNonce []byte) ([]byte, error) {
	if len(secret) != KeySize {
		return nil, errors.New("channel: relay secret must be 32 bytes")
	}
	if len(challengeNonce) == 0 {
		return nil, errors.New("channel: challenge nonce is empty")
	}
	return hkdf.Key(sha256.New, secret, challengeNonce, RegisterInfo, KeySize)
}

// SealRegister returns regNonce || AES-256-GCM(regKey, regNonce, plaintext)
// with empty AAD.
func SealRegister(regKey, nonce, plaintext []byte) ([]byte, error) {
	aead, err := newGCM(regKey)
	if err != nil {
		return nil, err
	}
	if len(nonce) != RegisterNonceSize {
		return nil, errors.New("channel: register nonce must be 12 bytes")
	}
	out := make([]byte, 0, len(nonce)+len(plaintext)+aead.Overhead())
	out = append(out, nonce...)
	return aead.Seal(out, nonce, plaintext, nil), nil
}

// OpenRegister reverses SealRegister.
func OpenRegister(regKey, sealed []byte) ([]byte, error) {
	aead, err := newGCM(regKey)
	if err != nil {
		return nil, err
	}
	if len(sealed) < RegisterNonceSize+aead.Overhead() {
		return nil, ErrAuth
	}
	nonce := sealed[:RegisterNonceSize]
	pt, err := aead.Open(nil, nonce, sealed[RegisterNonceSize:], nil)
	if err != nil {
		return nil, ErrAuth
	}
	return pt, nil
}

// RegisterMAC returns HMAC-SHA256(relaySecret, nodeNonce).
func RegisterMAC(secret, nodeNonce []byte) []byte {
	mac := hmac.New(sha256.New, secret)
	mac.Write(nodeNonce)
	return mac.Sum(nil)
}

// VerifyMAC compares two MACs in constant time.
func VerifyMAC(mac, expected []byte) bool {
	return len(mac) == len(expected) && len(mac) > 0 && subtle.ConstantTimeCompare(mac, expected) == 1
}

func newGCM(key []byte) (cipher.AEAD, error) {
	if len(key) != KeySize {
		return nil, errors.New("channel: AES-256 key must be 32 bytes")
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}
