package protocol

import (
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"time"
)

const (
	// ProtocolVersion identifies AstraVPN wire protocol v1.
	ProtocolVersion byte = 0x01

	// Packet Types
	PacketHandshakeInit byte = 0x01
	PacketHandshakeResp byte = 0x02
	PacketData          byte = 0x03
	PacketKeepalive     byte = 0x04
	PacketDisconnect    byte = 0x05

	// Header and payload sizes
	DataHeaderSize      = 16 // Version(1) + Type(1) + Reserved/PadHint(2) + SessionID(4) + Seq(8)
	HandshakeInitSize   = 104
	HandshakeRespSize   = 68
	MaxPacketSize       = 2048
	DefaultMTU          = 1380
	MaxMorphPadding     = 96
)

var (
	ErrPacketTooShort   = errors.New("packet too short")
	ErrUnsupportedVer   = errors.New("unsupported protocol version")
	ErrInvalidPacket    = errors.New("invalid packet structure")
	ErrInvalidTimestamp = errors.New("handshake timestamp outside acceptable skew window")
)

// HandshakeInit represents the client -> server tunnel initiation packet (104 bytes before optional morph pad).
// Layout:
//   [0]      Version (0x01)
//   [1]      Type (0x01)
//   [2:10]   PeerShortID (8 bytes) - identifies peer record on server
//   [10:14]  ClientSessionID (uint32)
//   [14:22]  Timestamp UnixNano (int64) - prevents handshake replay
//   [22:54]  ClientEphemeralPub (32 bytes X25519)
//   [54:86]  RandomObfuscationSalt (32 bytes) - makes every handshake indistinguishable from random noise
//   [86:102] MAC (16 bytes truncated HMAC-SHA256 with PSK)
//   [102:104] MorphPadLen (uint16) + [104:104+Pad] random bytes
type HandshakeInit struct {
	PeerShortID     [8]byte
	ClientSessionID uint32
	Timestamp       int64
	EphemeralPub    [32]byte
	ObfuscationSalt [32]byte
	MAC             [16]byte
	MorphPadding    []byte
}

// Marshal serializes HandshakeInit into wire bytes (excluding MAC calculation if MAC not yet set).
func (h *HandshakeInit) Marshal() []byte {
	padLen := len(h.MorphPadding)
	buf := make([]byte, HandshakeInitSize+padLen)
	buf[0] = ProtocolVersion
	buf[1] = PacketHandshakeInit
	copy(buf[2:10], h.PeerShortID[:])
	binary.BigEndian.PutUint32(buf[10:14], h.ClientSessionID)
	binary.BigEndian.PutUint64(buf[14:22], uint64(h.Timestamp))
	copy(buf[22:54], h.EphemeralPub[:])
	copy(buf[54:86], h.ObfuscationSalt[:])
	copy(buf[86:102], h.MAC[:])
	binary.BigEndian.PutUint16(buf[102:104], uint16(padLen))
	if padLen > 0 {
		copy(buf[104:], h.MorphPadding)
	}
	return buf
}

// BytesForMAC returns the deterministic header slice covered by the handshake MAC.
func (h *HandshakeInit) BytesForMAC() []byte {
	buf := make([]byte, 86)
	buf[0] = ProtocolVersion
	buf[1] = PacketHandshakeInit
	copy(buf[2:10], h.PeerShortID[:])
	binary.BigEndian.PutUint32(buf[10:14], h.ClientSessionID)
	binary.BigEndian.PutUint64(buf[14:22], uint64(h.Timestamp))
	copy(buf[22:54], h.EphemeralPub[:])
	copy(buf[54:86], h.ObfuscationSalt[:])
	return buf
}

// UnmarshalHandshakeInit parses wire bytes into a HandshakeInit structure.
func UnmarshalHandshakeInit(raw []byte) (*HandshakeInit, error) {
	if len(raw) < HandshakeInitSize {
		return nil, ErrPacketTooShort
	}
	if raw[0] != ProtocolVersion {
		return nil, ErrUnsupportedVer
	}
	if raw[1] != PacketHandshakeInit {
		return nil, ErrInvalidPacket
	}
	padLen := int(binary.BigEndian.Uint16(raw[102:104]))
	if len(raw) < HandshakeInitSize+padLen {
		return nil, ErrPacketTooShort
	}

	h := &HandshakeInit{
		ClientSessionID: binary.BigEndian.Uint32(raw[10:14]),
		Timestamp:       int64(binary.BigEndian.Uint64(raw[14:22])),
	}
	copy(h.PeerShortID[:], raw[2:10])
	copy(h.EphemeralPub[:], raw[22:54])
	copy(h.ObfuscationSalt[:], raw[54:86])
	copy(h.MAC[:], raw[86:102])
	if padLen > 0 {
		h.MorphPadding = make([]byte, padLen)
		copy(h.MorphPadding, raw[104:104+padLen])
	}
	return h, nil
}

// ValidateTimestamp checks that the handshake timestamp is within maxSkew of current server time.
func (h *HandshakeInit) ValidateTimestamp(maxSkew time.Duration) error {
	ts := time.Unix(0, h.Timestamp)
	diff := time.Since(ts)
	if diff < 0 {
		diff = -diff
	}
	if diff > maxSkew {
		return fmt.Errorf("%w: skew=%s", ErrInvalidTimestamp, diff)
	}
	return nil
}

// HandshakeResp represents the server -> client handshake response (68 bytes + optional morph pad).
// Layout:
//   [0]      Version (0x01)
//   [1]      Type (0x02)
//   [2:6]    ClientSessionID (uint32)
//   [6:10]   ServerSessionID (uint32)
//   [10:14]  AssignedIPv4 (4 bytes, e.g. 10.8.0.2)
//   [14:16]  SubnetPrefixLen (uint16, e.g. 24)
//   [16:48]  ServerEphemeralPub (32 bytes X25519)
//   [48:64]  MAC (16 bytes truncated HMAC-SHA256)
//   [64:68]  MTU (uint16) + MorphPadLen (uint16)
type HandshakeResp struct {
	ClientSessionID uint32
	ServerSessionID uint32
	AssignedIP      [4]byte
	PrefixLen       uint16
	EphemeralPub    [32]byte
	MAC             [16]byte
	MTU             uint16
	MorphPadding    []byte
}

// BytesForMAC returns the bytes covered by the server response MAC.
func (r *HandshakeResp) BytesForMAC() []byte {
	buf := make([]byte, 50)
	buf[0] = ProtocolVersion
	buf[1] = PacketHandshakeResp
	binary.BigEndian.PutUint32(buf[2:6], r.ClientSessionID)
	binary.BigEndian.PutUint32(buf[6:10], r.ServerSessionID)
	copy(buf[10:14], r.AssignedIP[:])
	binary.BigEndian.PutUint16(buf[14:16], r.PrefixLen)
	copy(buf[16:48], r.EphemeralPub[:])
	binary.BigEndian.PutUint16(buf[48:50], r.MTU)
	return buf
}

// Marshal serializes HandshakeResp into wire bytes.
func (r *HandshakeResp) Marshal() []byte {
	padLen := len(r.MorphPadding)
	buf := make([]byte, HandshakeRespSize+padLen)
	buf[0] = ProtocolVersion
	buf[1] = PacketHandshakeResp
	binary.BigEndian.PutUint32(buf[2:6], r.ClientSessionID)
	binary.BigEndian.PutUint32(buf[6:10], r.ServerSessionID)
	copy(buf[10:14], r.AssignedIP[:])
	binary.BigEndian.PutUint16(buf[14:16], r.PrefixLen)
	copy(buf[16:48], r.EphemeralPub[:])
	copy(buf[48:64], r.MAC[:])
	binary.BigEndian.PutUint16(buf[64:66], r.MTU)
	binary.BigEndian.PutUint16(buf[66:68], uint16(padLen))
	if padLen > 0 {
		copy(buf[68:], r.MorphPadding)
	}
	return buf
}

// UnmarshalHandshakeResp parses wire bytes into a HandshakeResp structure.
func UnmarshalHandshakeResp(raw []byte) (*HandshakeResp, error) {
	if len(raw) < HandshakeRespSize {
		return nil, ErrPacketTooShort
	}
	if raw[0] != ProtocolVersion {
		return nil, ErrUnsupportedVer
	}
	if raw[1] != PacketHandshakeResp {
		return nil, ErrInvalidPacket
	}
	padLen := int(binary.BigEndian.Uint16(raw[66:68]))
	if len(raw) < HandshakeRespSize+padLen {
		return nil, ErrPacketTooShort
	}

	r := &HandshakeResp{
		ClientSessionID: binary.BigEndian.Uint32(raw[2:6]),
		ServerSessionID: binary.BigEndian.Uint32(raw[6:10]),
		PrefixLen:       binary.BigEndian.Uint16(raw[14:16]),
		MTU:             binary.BigEndian.Uint16(raw[64:66]),
	}
	copy(r.AssignedIP[:], raw[10:14])
	copy(r.EphemeralPub[:], raw[16:48])
	copy(r.MAC[:], raw[48:64])
	if padLen > 0 {
		r.MorphPadding = make([]byte, padLen)
		copy(r.MorphPadding, raw[68:68+padLen])
	}
	return r, nil
}

// DataPacket represents an encrypted tunnel packet (Data, Keepalive, or Disconnect).
// Wire format:
//   Header (16 bytes, unencrypted AAD authenticated by AES-256-GCM):
//     [0]     Version (0x01)
//     [1]     PacketType (0x03 Data | 0x04 Keepalive | 0x05 Disconnect)
//     [2:4]   Flags / Reserved (uint16)
//     [4:8]   SessionID (uint32)
//     [8:16]  SequenceNumber (uint64)
//   Ciphertext (AEAD encrypted Envelope + 16B GCM Tag):
//     Inner Plaintext Envelope before encryption:
//       [0:2]               PayloadLength (uint16)
//       [2 : 2+PayloadLen]  Actual IPv4/IPv6 packet (empty for Keepalive/Disconnect)
//       [2+PayloadLen : ..] Random DPI Morphing Padding (0..MaxMorphPadding bytes)
type DataHeader struct {
	Version   byte
	Type      byte
	Flags     uint16
	SessionID uint32
	Seq       uint64
}

// EncodeHeader writes the 16-byte AAD header.
func (dh *DataHeader) Encode() [DataHeaderSize]byte {
	var hdr [DataHeaderSize]byte
	hdr[0] = dh.Version
	hdr[1] = dh.Type
	binary.BigEndian.PutUint16(hdr[2:4], dh.Flags)
	binary.BigEndian.PutUint32(hdr[4:8], dh.SessionID)
	binary.BigEndian.PutUint64(hdr[8:16], dh.Seq)
	return hdr
}

// DecodeDataHeader parses the 16-byte AAD header from raw wire packet.
func DecodeDataHeader(raw []byte) (DataHeader, error) {
	var dh DataHeader
	if len(raw) < DataHeaderSize {
		return dh, ErrPacketTooShort
	}
	if raw[0] != ProtocolVersion {
		return dh, ErrUnsupportedVer
	}
	dh.Version = raw[0]
	dh.Type = raw[1]
	dh.Flags = binary.BigEndian.Uint16(raw[2:4])
	dh.SessionID = binary.BigEndian.Uint32(raw[4:8])
	dh.Seq = binary.BigEndian.Uint64(raw[8:16])
	return dh, nil
}

// PackInnerPayload wraps an IP packet with a 2-byte length prefix and random DPI-resistance padding.
func PackInnerPayload(ipPacket []byte, enableMorphing bool) ([]byte, error) {
	if len(ipPacket) > 65500 {
		return nil, errors.New("payload exceeds max frame size")
	}
	padLen := 0
	if enableMorphing && len(ipPacket) < 1200 {
		var rnd [1]byte
		if _, err := rand.Read(rnd[:]); err == nil {
			padLen = int(rnd[0]) % MaxMorphPadding
		}
	}
	inner := make([]byte, 2+len(ipPacket)+padLen)
	binary.BigEndian.PutUint16(inner[0:2], uint16(len(ipPacket)))
	copy(inner[2:2+len(ipPacket)], ipPacket)
	if padLen > 0 {
		_, _ = rand.Read(inner[2+len(ipPacket):])
	}
	return inner, nil
}

// UnpackInnerPayload strips the random morphing padding and extracts the exact IP packet.
func UnpackInnerPayload(inner []byte) ([]byte, error) {
	if len(inner) < 2 {
		return nil, ErrInvalidPacket
	}
	pktLen := int(binary.BigEndian.Uint16(inner[0:2]))
	if 2+pktLen > len(inner) {
		return nil, ErrInvalidPacket
	}
	return inner[2 : 2+pktLen], nil
}

// GenerateMorphPad creates random padding bytes (8..64 bytes) for handshake packets.
func GenerateMorphPad() []byte {
	var b [1]byte
	_, _ = rand.Read(b[:])
	padLen := 8 + int(b[0]%48)
	pad := make([]byte, padLen)
	_, _ = rand.Read(pad)
	return pad
}

// ExtractIPv4Addresses extracts Source and Destination IPv4 addresses from a raw IPv4 packet.
func ExtractIPv4Addresses(pkt []byte) (src [4]byte, dst [4]byte, ok bool) {
	if len(pkt) < 20 {
		return src, dst, false
	}
	version := pkt[0] >> 4
	if version != 4 {
		return src, dst, false
	}
	copy(src[:], pkt[12:16])
	copy(dst[:], pkt[16:20])
	return src, dst, true
}
