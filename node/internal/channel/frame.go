package channel

import (
	"crypto/cipher"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"math"
	"sync"
)

// Sealed frame layout: ver(1) || seq(8 BE) || nonce(12) || ciphertext || tag(16).
// AAD = ver(1) || seq(8 BE) || dir(1).
const (
	FrameVersion        byte = 1
	FrameHeaderSize          = 1 + 8 + FrameNonceSize
	FrameTagSize             = 16
	MinSealedFrameBytes      = FrameHeaderSize + FrameTagSize
	MaxSealedFrameBytes      = 8 << 20

	DirAppToNode byte = 0x01
	DirNodeToApp byte = 0x02
)

// Sealer encrypts one direction of a sealed channel. Sequence numbers start at
// 1 and increment per frame; nonces are fresh random 12-byte values.
type Sealer struct {
	aead cipher.AEAD
	dir  byte
	mu   sync.Mutex
	seq  uint64

	nonceFn func() ([]byte, error) // test seam; nil uses crypto/rand
}

// NewSealer builds a sealer for key and direction (DirAppToNode or DirNodeToApp).
func NewSealer(key []byte, dir byte) (*Sealer, error) {
	aead, err := newGCM(key)
	if err != nil {
		return nil, err
	}
	if err := validateDir(dir); err != nil {
		return nil, err
	}
	return &Sealer{aead: aead, dir: dir}, nil
}

func validateDir(dir byte) error {
	if dir != DirAppToNode && dir != DirNodeToApp {
		return errors.New("channel: invalid sealed frame direction")
	}
	return nil
}

// Seal encrypts plaintext into the next sealed frame.
func (s *Sealer) Seal(plaintext []byte) ([]byte, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.seq == math.MaxUint64 {
		return nil, errors.New("channel: sequence space exhausted")
	}
	nonce := make([]byte, FrameNonceSize)
	if s.nonceFn != nil {
		var err error
		if nonce, err = s.nonceFn(); err != nil {
			return nil, err
		}
	} else {
		if _, err := rand.Read(nonce); err != nil {
			return nil, err
		}
	}
	if len(nonce) != FrameNonceSize {
		return nil, errors.New("channel: invalid frame nonce length")
	}
	s.seq++
	return s.sealWithSeq(s.seq, nonce, plaintext)
}

func (s *Sealer) sealWithSeq(seq uint64, nonce, plaintext []byte) ([]byte, error) {
	frame := make([]byte, FrameHeaderSize, FrameHeaderSize+len(plaintext)+FrameTagSize)
	frame[0] = FrameVersion
	binary.BigEndian.PutUint64(frame[1:9], seq)
	copy(frame[9:FrameHeaderSize], nonce)
	var aad [10]byte
	aad[0] = FrameVersion
	binary.BigEndian.PutUint64(aad[1:9], seq)
	aad[9] = s.dir
	return s.aead.Seal(frame, nonce, plaintext, aad[:]), nil
}

// Opener decrypts one direction of a sealed channel and rejects replays,
// out-of-order sequence numbers, bad versions and AEAD failures.
type Opener struct {
	aead    cipher.AEAD
	dir     byte
	lastSeq uint64
}

// NewOpener builds an opener for key and direction (direction of frames it
// will receive).
func NewOpener(key []byte, dir byte) (*Opener, error) {
	aead, err := newGCM(key)
	if err != nil {
		return nil, err
	}
	if err := validateDir(dir); err != nil {
		return nil, err
	}
	return &Opener{aead: aead, dir: dir}, nil
}

// Open validates and decrypts a sealed frame.
func (o *Opener) Open(frame []byte) ([]byte, error) {
	if len(frame) > MaxSealedFrameBytes {
		return nil, ErrFrameTooLarge
	}
	if len(frame) < MinSealedFrameBytes {
		return nil, ErrBadFrame
	}
	if frame[0] != FrameVersion {
		return nil, ErrBadVersion
	}
	seq := binary.BigEndian.Uint64(frame[1:9])
	if seq == 0 || seq <= o.lastSeq {
		return nil, ErrReplay
	}
	nonce := frame[9:FrameHeaderSize]
	var aad [10]byte
	aad[0] = FrameVersion
	binary.BigEndian.PutUint64(aad[1:9], seq)
	aad[9] = o.dir
	plaintext, err := o.aead.Open(nil, nonce, frame[FrameHeaderSize:], aad[:])
	if err != nil {
		return nil, ErrAuth
	}
	o.lastSeq = seq
	return plaintext, nil
}

// LastSeq reports the highest sequence accepted so far.
func (o *Opener) LastSeq() uint64 { return o.lastSeq }

// Seq reports the last sequence sealed so far.
func (s *Sealer) Seq() uint64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.seq
}
