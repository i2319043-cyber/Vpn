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
	"log"
	"math/big"
	"net"
	"os"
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
// LoadTLSConfig builds the TLS configuration used by the fallback listener.
//
// Production deployments should point this at a real certificate and key (Let's Encrypt via
// Caddy or certbot). A self-signed decoy is trivially fingerprinted by DPI: the chain leads to
// nobody, the name does not match any real site, and the serial is random. A genuine
// certificate for a real domain is indistinguishable from ordinary HTTPS.
// leafCertificate parses the leaf of a loaded keypair, tolerating certificates whose Leaf
// field was not populated by tls.LoadX509KeyPair.
func leafCertificate(c *tls.Certificate) *x509.Certificate {
	if c == nil || len(c.Certificate) == 0 {
		return nil
	}
	if c.Leaf != nil {
		return c.Leaf
	}
	leaf, err := x509.ParseCertificate(c.Certificate[0])
	if err != nil {
		return nil
	}
	c.Leaf = leaf
	return leaf
}

func LoadTLSConfig(certFile, keyFile string) (*tls.Config, error) {
	if certFile == "" || keyFile == "" {
		return generateSelfSignedTLSConfig()
	}
	// A missing or half-renewed certificate must not take the whole VPN down: the UDP data
	// plane is what keeps working subscribers online. Log loudly and serve the decoy instead,
	// then pick the real certificate up on the next restart.
	if _, statErr := os.Stat(certFile); statErr != nil {
		log.Printf("WARN: TLS certificate %s unavailable (%v) — falling back to the self-signed decoy; the WebSocket/TLS rungs will fail verification until it is restored", certFile, statErr)
		return generateSelfSignedTLSConfig()
	}
	cert, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return nil, fmt.Errorf("load TLS keypair (%s, %s): %w", certFile, keyFile, err)
	}
	// Say out loud WHICH certificate went live. Without this line, "the certificate did not
	// change" is indistinguishable from "the file was never picked up" in journalctl.
	if leaf := leafCertificate(&cert); leaf != nil {
		issuer := leaf.Issuer.CommonName
		if issuer == "" {
			issuer = leaf.Issuer.Organization[0]
		}
		expires := leaf.NotAfter.Format("2006-01-02")
		if time.Now().After(leaf.NotAfter) {
			log.Printf("WARN: TLS certificate %s EXPIRED on %s — clients will reject it", leaf.Subject.CommonName, expires)
		}
		log.Printf("TLS fallback certificate: %q issued by %q, valid until %s", leaf.Subject.CommonName, issuer, expires)
	}
	return &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS13,
		NextProtos:   []string{"h2", "http/1.1"},
		// A real website negotiates a session ticket and resumes; a server that never issues
		// one is a fingerprint of a hand-rolled tunnel.
		SessionTicketsDisabled: false,
	}, nil
}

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
	return s.EnableTLSFallbackWithCert(listenAddr, "", "")
}

// EnableTLSFallbackWithCert starts the fallback listener with a real certificate when provided.
// An empty pair falls back to the built-in self-signed decoy (lab/demo use only).
func (s *Server) EnableTLSFallbackWithCert(listenAddr, certFile, keyFile string) error {
	if listenAddr == "" {
		return nil
	}
	tlsCfg, err := LoadTLSConfig(certFile, keyFile)
	if err != nil {
		return fmt.Errorf("build TLS config: %w", err)
	}
	if certFile != "" {
		// With a real certificate in place, remember which name it was issued for so the
		// listener can tell "our domain" from "someone probing us by IP".
		if leaf := leafCertificate(&tlsCfg.Certificates[0]); leaf != nil {
			s.tlsCertName = leaf.Subject.CommonName
			for _, dns := range leaf.DNSNames {
				s.tlsCertAltName = append(s.tlsCertAltName, dns)
			}
		}
	}
	ln, err := tls.Listen("tcp", listenAddr, tlsCfg)
	if err != nil {
		return fmt.Errorf("listen TLS %s: %w", listenAddr, err)
	}
	s.tlsListener = ln
	certLabel := "self-signed decoy (no certificate configured)"
	if certFile != "" {
		certLabel = s.tlsCertName
		if certLabel == "" {
			certLabel = certFile
		}
	}
	s.addEvent("INFO", fmt.Sprintf("TLS 1.3 Fallback Listener active on TCP %s (ALPN h2/http1.1, cert: %s)", ln.Addr().String(), certLabel))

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
