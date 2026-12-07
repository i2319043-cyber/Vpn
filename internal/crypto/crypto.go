package crypto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"sync"
	"sync/atomic"
)

const (
	KeySize   = 32 // 256-bit key
	NonceSize = 12 // 96-bit GCM nonce
	TagSize   = 16 // 128-bit GCM auth tag
)

var (
	ErrReplayDetected  = errors.New("replay attack detected or out-of-window packet")
	ErrInvalidKey      = errors.New("invalid cryptographic key length")
	ErrAuthFailed      = errors.New("packet authentication failed")
	ErrInvalidKeypair  = errors.New("invalid X25519 keypair")
	ErrSessionNotReady = errors.New("cipher session not initialized")
)

// KeyPair holds an X25519 private and public key pair.
type KeyPair struct {
	PrivateKey *ecdh.PrivateKey
	PublicKey  *ecdh.PublicKey
}

// GenerateKeyPair creates a fresh X25519 keypair using crypto/rand.
func GenerateKeyPair() (*KeyPair, error) {
	curve := ecdh.X25519()
	priv, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate X25519 key: %w", err)
	}
	return &KeyPair{
		PrivateKey: priv,
		PublicKey:  priv.PublicKey(),
	}, nil
}

// KeyPairFromPrivateHex loads an X25519 keypair from a hex-encoded 32-byte private key.
func KeyPairFromPrivateHex(privHex string) (*KeyPair, error) {
	raw, err := hex.DecodeString(privHex)
	if err != nil {
		return nil, fmt.Errorf("decode private key hex: %w", err)
	}
	priv, err := ecdh.X25519().NewPrivateKey(raw)
	if err != nil {
		return nil, fmt.Errorf("parse X25519 private key: %w", err)
	}
	return &KeyPair{
		PrivateKey: priv,
		PublicKey:  priv.PublicKey(),
	}, nil
}

// ParsePublicKeyHex parses a 32-byte hex-encoded X25519 public key.
func ParsePublicKeyHex(pubHex string) (*ecdh.PublicKey, error) {
	raw, err := hex.DecodeString(pubHex)
	if err != nil {
		return nil, fmt.Errorf("decode public key hex: %w", err)
	}
	return ParsePublicKeyBytes(raw)
}

// ParsePublicKeyBytes parses raw 32-byte X25519 public key bytes.
func ParsePublicKeyBytes(raw []byte) (*ecdh.PublicKey, error) {
	pub, err := ecdh.X25519().NewPublicKey(raw)
	if err != nil {
		return nil, fmt.Errorf("parse X25519 public key: %w", err)
	}
	return pub, nil
}

// PrivateHex returns the 32-byte hex representation of the private key.
func (kp *KeyPair) PrivateHex() string {
	return hex.EncodeToString(kp.PrivateKey.Bytes())
}

// PublicHex returns the 32-byte hex representation of the public key.
func (kp *KeyPair) PublicHex() string {
	return hex.EncodeToString(kp.PublicKey.Bytes())
}

// GenerateRandomBytes generates n cryptographically secure random bytes.
func GenerateRandomBytes(n int) ([]byte, error) {
	b := make([]byte, n)
	if _, err := io.ReadFull(rand.Reader, b); err != nil {
		return nil, err
	}
	return b, nil
}

// GeneratePSKHex creates a 32-byte random Pre-Shared Key encoded as hex.
func GeneratePSKHex() (string, error) {
	b, err := GenerateRandomBytes(KeySize)
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// GenerateTokenBase64 creates a URL-safe random token for API or Peer IDs.
func GenerateTokenBase64(numBytes int) (string, error) {
	b, err := GenerateRandomBytes(numBytes)
	if err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// HKDFExtract implements RFC 5869 HKDF-Extract using HMAC-SHA256.
func HKDFExtract(salt, ikm []byte) []byte {
	if len(salt) == 0 {
		salt = make([]byte, sha256.Size)
	}
	mac := hmac.New(sha256.New, salt)
	mac.Write(ikm)
	return mac.Sum(nil)
}

// HKDFExpand implements RFC 5869 HKDF-Expand using HMAC-SHA256.
func HKDFExpand(prk, info []byte, length int) ([]byte, error) {
	if length > 255*sha256.Size {
		return nil, errors.New("hkdf: requested length too large")
	}
	var (
		out  []byte
		prev []byte
		ctr  byte = 1
	)
	for len(out) < length {
		mac := hmac.New(sha256.New, prk)
		mac.Write(prev)
		mac.Write(info)
		mac.Write([]byte{ctr})
		prev = mac.Sum(nil)
		out = append(out, prev...)
		ctr++
	}
	return out[:length], nil
}

// DeriveSessionKeys derives directional TX and RX 256-bit keys and a 4-byte nonce prefix
// from static & ephemeral ECDH secrets, PSK, and handshake transcript.
func DeriveSessionKeys(
	ephemeralShared []byte,
	staticShared []byte,
	psk []byte,
	transcript []byte,
	isInitiator bool,
) (sendKey, recvKey []byte, sendSalt, recvSalt [4]byte, err error) {
	ikm := make([]byte, 0, len(ephemeralShared)+len(staticShared)+len(psk))
	ikm = append(ikm, ephemeralShared...)
	ikm = append(ikm, staticShared...)
	ikm = append(ikm, psk...)

	prk := HKDFExtract(transcript, ikm)
	material, err := HKDFExpand(prk, []byte("AstraVPN-v1-SessionKeys"), 72)
	if err != nil {
		return nil, nil, sendSalt, recvSalt, err
	}

	initiatorKey := material[0:32]
	responderKey := material[32:64]
	var initSalt, respSalt [4]byte
	copy(initSalt[:], material[64:68])
	copy(respSalt[:], material[68:72])

	if isInitiator {
		return initiatorKey, responderKey, initSalt, respSalt, nil
	}
	return responderKey, initiatorKey, respSalt, initSalt, nil
}

// ComputeMAC computes HMAC-SHA256 truncated to 16 bytes for handshake authentication.
func ComputeMAC(key, data []byte) [16]byte {
	mac := hmac.New(sha256.New, key)
	mac.Write(data)
	sum := mac.Sum(nil)
	var out [16]byte
	copy(out[:], sum[:16])
	return out
}

// VerifyMAC checks a 16-byte truncated HMAC-SHA256 in constant time.
func VerifyMAC(key, data []byte, expected [16]byte) bool {
	computed := ComputeMAC(key, data)
	return hmac.Equal(computed[:], expected[:])
}

// ReplayFilter implements a 64-packet sliding window anti-replay filter (RFC 6479 style).
type ReplayFilter struct {
	mu     sync.Mutex
	lastSeq uint64
	bitmap  uint64
}

// ValidateAndUpdate returns true if seq is fresh and updates the sliding window.
func (rf *ReplayFilter) ValidateAndUpdate(seq uint64) bool {
	if seq == 0 {
		return false // Sequence numbers start at 1
	}
	rf.mu.Lock()
	defer rf.mu.Unlock()

	if seq > rf.lastSeq {
		shift := seq - rf.lastSeq
		if shift >= 64 {
			rf.bitmap = 1
		} else {
			rf.bitmap = (rf.bitmap << shift) | 1
		}
		rf.lastSeq = seq
		return true
	}

	diff := rf.lastSeq - seq
	if diff >= 64 {
		return false // Too old
	}
	mask := uint64(1) << diff
	if rf.bitmap&mask != 0 {
		return false // Duplicate packet
	}
	rf.bitmap |= mask
	return true
}

// CipherSession manages directional AEAD (AES-256-GCM) encryption/decryption and anti-replay.
type CipherSession struct {
	sendAEAD cipher.AEAD
	recvAEAD cipher.AEAD
	sendSalt [4]byte
	recvSalt [4]byte
	sendSeq  atomic.Uint64
	replay   ReplayFilter
}

// NewCipherSession creates an authenticated encryption session for a VPN tunnel.
func NewCipherSession(sendKey, recvKey []byte, sendSalt, recvSalt [4]byte) (*CipherSession, error) {
	if len(sendKey) != KeySize || len(recvKey) != KeySize {
		return nil, ErrInvalidKey
	}
	sendBlock, err := aes.NewCipher(sendKey)
	if err != nil {
		return nil, err
	}
	sendGCM, err := cipher.NewGCM(sendBlock)
	if err != nil {
		return nil, err
	}

	recvBlock, err := aes.NewCipher(recvKey)
	if err != nil {
		return nil, err
	}
	recvGCM, err := cipher.NewGCM(recvBlock)
	if err != nil {
		return nil, err
	}

	return &CipherSession{
		sendAEAD: sendGCM,
		recvAEAD: recvGCM,
		sendSalt: sendSalt,
		recvSalt: recvSalt,
	}, nil
}

// NextSeq atomically increments and returns the next outbound sequence number (starts at 1).
func (cs *CipherSession) NextSeq() uint64 {
	return cs.sendSeq.Add(1)
}

// Seal encrypts plaintext with AES-256-GCM using a deterministic unique 96-bit nonce (4B salt || 8B seq)
// and authenticates additionalData (the packet header).
func (cs *CipherSession) Seal(seq uint64, additionalData, plaintext []byte) []byte {
	var nonce [NonceSize]byte
	copy(nonce[0:4], cs.sendSalt[:])
	binary.BigEndian.PutUint64(nonce[4:12], seq)
	return cs.sendAEAD.Seal(nil, nonce[:], plaintext, additionalData)
}

// Open verifies anti-replay window and decrypts ciphertext with AES-256-GCM.
func (cs *CipherSession) Open(seq uint64, additionalData, ciphertext []byte) ([]byte, error) {
	var nonce [NonceSize]byte
	copy(nonce[0:4], cs.recvSalt[:])
	binary.BigEndian.PutUint64(nonce[4:12], seq)

	plaintext, err := cs.recvAEAD.Open(nil, nonce[:], ciphertext, additionalData)
	if err != nil {
		return nil, ErrAuthFailed
	}

	// Update replay window only after authentic AEAD verification succeeds
	if !cs.replay.ValidateAndUpdate(seq) {
		return nil, ErrReplayDetected
	}
	return plaintext, nil
}
