package engine

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"sync"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/protocol"
)

// tlsFrameConn wraps a TLS/TCP stream into length-prefixed AstraVPN frames:
//
//	[0:2] uint16 frameLen (BigEndian)
//	[2 : 2+frameLen] AstraVPN wire packet (identical to UDP wire packet)
//
// Over the wire, DPI sees a standard TLS 1.3 HTTPS stream (`h2` / `http/1.1` ALPN),
// while the inner tunnel retains full X25519+PSK mutual authentication and AES-256-GCM.
type tlsFrameConn struct {
	conn    net.Conn
	writeMu sync.Mutex
}

func newTLSFrameConn(c net.Conn) *tlsFrameConn {
	return &tlsFrameConn{conn: c}
}

func (tc *tlsFrameConn) WriteFrame(pkt []byte) error {
	if len(pkt) > 65530 {
		return errors.New("frame too large")
	}
	tc.writeMu.Lock()
	defer tc.writeMu.Unlock()

	buf := make([]byte, 2+len(pkt))
	binary.BigEndian.PutUint16(buf[0:2], uint16(len(pkt)))
	copy(buf[2:], pkt)
	_ = tc.conn.SetWriteDeadline(time.Now().Add(8 * time.Second))
	_, err := tc.conn.Write(buf)
	return err
}

func (tc *tlsFrameConn) ReadFrame(maxBuf []byte) (int, error) {
	var lenHdr [2]byte
	if _, err := io.ReadFull(tc.conn, lenHdr[:]); err != nil {
		return 0, err
	}
	frameLen := int(binary.BigEndian.Uint16(lenHdr[:]))
	if frameLen == 0 || frameLen > len(maxBuf) {
		return 0, protocol.ErrInvalidPacket
	}
	if _, err := io.ReadFull(tc.conn, maxBuf[:frameLen]); err != nil {
		return 0, err
	}
	return frameLen, nil
}

func (tc *tlsFrameConn) Close() error {
	return tc.conn.Close()
}

func (tc *tlsFrameConn) RemoteAddrString() string {
	return tc.conn.RemoteAddr().String()
}

// generateSelfSignedTLSConfig creates an in-memory TLS 1.3 certificate mimicking a standard web server.
// Security of the VPN tunnel itself does NOT depend on CA trust because AstraVPN performs its own
// inner X25519 + PSK + HKDF mutual authentication inside the TLS stream.
func generateSelfSignedTLSConfig() (*tls.Config, error) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	serial, _ := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	tmpl := x509.Certificate{
		SerialNumber: serial,
		Subject: pkix.Name{
			CommonName:   "cdn.cloudflare-ech.com",
			Organization: []string{"Cloud Edge Services"},
		},
		NotBefore:             time.Now().Add(-1 * time.Hour),
		NotAfter:              time.Now().Add(365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		DNSNames:              []string{"cdn.cloudflare-ech.com", "localhost"},
	}
	der, err := x509.CreateCertificate(rand.Reader, &tmpl, &tmpl, &priv.PublicKey, priv)
	if err != nil {
		return nil, err
	}
	cert := tls.Certificate{
		Certificate: [][]byte{der},
		PrivateKey:  priv,
	}
	return &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS13,
		NextProtos:   []string{"h2", "http/1.1"},
	}, nil
}

// EnableTLSFallback starts a TCP/TLS 1.3 listener (e.g. on :443 or :8443) so clients on networks
// that block or throttle UDP can automatically tunnel AstraVPN inside HTTPS/TLS.
func (s *Server) EnableTLSFallback(listenAddr string) error {
	if listenAddr == "" {
		return nil
	}
	tlsCfg, err := generateSelfSignedTLSConfig()
	if err != nil {
		return fmt.Errorf("generate TLS config: %w", err)
	}
	ln, err := tls.Listen("tcp", listenAddr, tlsCfg)
	if err != nil {
		return fmt.Errorf("listen TLS %s: %w", listenAddr, err)
	}
	s.tlsListener = ln
	s.addEvent("INFO", fmt.Sprintf("TLS 1.3 Fallback Listener active on TCP %s (ALPN h2/http1.1)", ln.Addr().String()))

	s.wg.Add(1)
	go s.tlsAcceptLoop(ln)
	return nil
}

// TLSAddr returns the bound TCP/TLS fallback address if active.
func (s *Server) TLSAddr() string {
	if s.tlsListener == nil {
		return ""
	}
	return s.tlsListener.Addr().String()
}

func (s *Server) tlsAcceptLoop(ln net.Listener) {
	defer s.wg.Done()
	for {
		conn, err := ln.Accept()
		if err != nil {
			select {
			case <-s.stopCh:
				return
			default:
				continue
			}
		}
		go s.serveTLSClient(conn)
	}
}

func (s *Server) serveTLSClient(rawConn net.Conn) {
	fc := newTLSFrameConn(rawConn)
	defer fc.Close()

	buf := make([]byte, protocol.MaxPacketSize)
	for {
		_ = rawConn.SetReadDeadline(time.Now().Add(SessionIdleTTL))
		n, err := fc.ReadFrame(buf)
		if err != nil {
			return
		}
		if n < 2 || buf[0] != protocol.ProtocolVersion {
			return // Drop invalid probe immediately
		}
		pkt := make([]byte, n)
		copy(pkt, buf[:n])

		switch pkt[1] {
		case protocol.PacketHandshakeInit:
			s.handleHandshakeInitStream(pkt, fc)
		case protocol.PacketData, protocol.PacketKeepalive, protocol.PacketDisconnect:
			s.handleEncryptedPacketStream(pkt, fc)
		}
	}
}

// ServeHijackedStream handles an HTTP 101 Upgraded WebSocket stream (e.g. wss://.../api/tunnel/ws)
// using RFC 6455 binary WebSocket frames carrying length-prefixed AstraVPN encrypted packets.
func (s *Server) ServeHijackedStream(rawConn net.Conn) {
	s.serveTLSClient(newWSBinaryConn(rawConn, rawConn, false))
}
