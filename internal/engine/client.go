package engine

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/url"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/protocol"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

// Client manages an outbound AstraVPN Dual-Transport (UDP + TCP/TLS 1.3 Fallback) tunnel.
type Client struct {
	cfg              *store.ClientProfileConfig
	endpointOverride string
	transportPref    string // "auto" (default: UDP then TLS fallback), "udp", or "tls"
	activeTransport  string // "udp" or "tls"
	protectSocket    func(fd int) error
	resolveHost      func(host string) string
	// resolveIPv6 overrides the IPv6 address lookup (tests only; nil uses the real resolver).
	resolveIPv6 func(hostPort string, timeout time.Duration) (string, error)
	// activeFamily is "ipv4" or "ipv6": the address family of the established session.
	activeFamily string
	// lastDefaultUDPTarget / lastDefaultTLSTarget remember what the default family resolved
	// to, so the IPv6 attempt can be skipped when it would dial the very same address.
	lastDefaultUDPTarget string
	lastDefaultTLSTarget string

	// attachMu guards tunDev/ownsTUN. On every reconnection a new session is established
	// while the previous Client is still forwarding, so old.Close() runs concurrently with
	// newClient.AttachTUN(). Without the lock, Close() could see the NEW device and close it,
	// tearing down the tunnel that was just built.
	attachMu sync.Mutex
	tunDev   tun.Device
	ownsTUN  bool

	udpConn    *net.UDPConn
	serverAddr *net.UDPAddr
	tlsStream  *tlsFrameConn

	clientSessionID uint32
	serverSessionID uint32
	assignedIP      [4]byte
	prefixLen       uint16
	mtu             uint16
	cipher          *crypto.CipherSession

	rxBytes                atomic.Uint64
	txBytes                atomic.Uint64
	lastPongNs             atomic.Int64
	lastKeepaliveSentNs    atomic.Int64
	lastKeepaliveRTTMillis atomic.Int64
	wsConn                 *wsBinaryConn

	// deadCh fires exactly once when the tunnel is declared dead: the read loop hit an
	// unrecoverable transport error, the server sent an authenticated disconnect, or no
	// keepalive pong arrived within deadAfter. Android's VpnService watches IsDead()
	// and rebuilds the tunnel, because a VPN that silently stops forwarding must
	// never keep reporting "ЗАЩИЩЕНО".
	deadCh     chan struct{}
	deadOnce   sync.Once
	deadReason atomic.Uint32
	deadAfter  time.Duration

	// wsEndpoint is the stealth WebSocket tunnel advertised by the Control Plane: real domain,
	// real certificate, random path. Used only when UDP and direct TLS both fail.
	wsEndpoint string

	stopCh chan struct{}
	wg     sync.WaitGroup
}

// ErrTunnelDead is reported by forwarding loops that gave up on a broken transport.
var ErrTunnelDead = errors.New("tunnel transport is dead")

const (
	deadReasonNone uint32 = iota
	deadReasonServerDisconnect
	deadReasonTransportReadError
	deadReasonSilenceTimeout
	deadReasonKeepaliveWriteError
)

// keepaliveInterval is how often the client pings the server on an idle tunnel.
//
// This number decides how long a dead path can go unnoticed, and that is the whole ball
// game for long-lived connections. With a 20 s interval and a 60 s silence threshold the
// worst case was 80 s of a tunnel that looked alive while nothing was moving: the phone's
// TCP stack kept the sockets open, the browser kept waiting, and a chat stream (arena.ai)
// was long dead by the time the watchdog noticed. 10 s halves the blind window and costs
// ~40 bytes of ciphertext per ping — cheaper than any dropped request.
const keepaliveInterval = 10 * time.Second

// deadAfterDefault is how long the tunnel may stay silent before it is declared dead.
// The keepalive loop pings every keepaliveInterval and the server answers with an encrypted
// pong, so 30 s is three consecutive unanswered pings.
//
// 30 s (was 60 s): on a mobile carrier a dead path is usually a NAT rebind or a cell
// handover, and the tunnel must be rebuilt before the browser gives up on its own. Worst
// case detection is now keepaliveInterval + deadAfter = 40 s, and the common case (the very
// next ping after the path dies) is ~10-20 s.
const deadAfterDefault = 30 * time.Second

// Escalation ladder for the auto transport: cheap-and-fast first, then progressively more
// "normal looking" traffic. A DPI-throttled network therefore costs ~7 s instead of ~30 s,
// and the last rung (WebSocket on 443) is indistinguishable from ordinary HTTPS.
const (
	ladderUDPTimeout = 1500 * time.Millisecond
	ladderTLSTimeout = 6 * time.Second
	ladderWSTimeout  = 10 * time.Second
)

// NewClient prepares a VPN client from an exported ClientProfileConfig (defaults to Dual-Transport "auto").
func NewClient(cfg *store.ClientProfileConfig, endpointOverride string, tunDev tun.Device) (*Client, error) {
	return NewClientWithSocketProtector(cfg, endpointOverride, tunDev, nil)
}

// NewClientWithSocketProtector prepares a VPN client and optionally invokes protectSocket(fd)
// on underlying UDP/TCP sockets (required by Android VpnService.protect(fd)).
func NewClientWithSocketProtector(
	cfg *store.ClientProfileConfig,
	endpointOverride string,
	tunDev tun.Device,
	protectSocket func(fd int) error,
) (*Client, error) {
	if cfg == nil {
		return nil, errors.New("nil client profile config")
	}

	var sidBuf [4]byte
	_, _ = rand.Read(sidBuf[:])
	clientSID := binary.BigEndian.Uint32(sidBuf[:])
	if clientSID == 0 {
		clientSID = 1
	}

	return &Client{
		cfg:              cfg,
		endpointOverride: strings.TrimSpace(endpointOverride),
		transportPref:    "auto",
		protectSocket:    protectSocket,
		tunDev:           tunDev,
		ownsTUN:          tunDev != nil,
		clientSessionID:  clientSID,
		deadCh:           make(chan struct{}),
		deadAfter:        deadAfterDefault,
		stopCh:           make(chan struct{}),
	}, nil
}

// SetHostResolver attaches an OS-native DNS resolver (e.g. Android Java InetAddress).
func (c *Client) SetHostResolver(fn func(host string) string) {
	c.resolveHost = fn
}

// SetTransportMode sets "auto" (UDP with automatic TLS fallback), "udp", or "tls".
func (c *Client) SetTransportMode(mode string) {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case "udp", "tls", "auto":
		c.transportPref = strings.ToLower(strings.TrimSpace(mode))
	default:
		c.transportPref = "auto"
	}
}

// ActiveTransport returns the transport ("udp" or "tls") negotiated during Handshake.
func (c *Client) ActiveTransport() string {
	return c.activeTransport
}

// Handshake performs the authenticated X25519 + PSK handshake.
// In "auto" mode, it attempts low-latency UDP first (~1.5s) and automatically falls back
// to TCP/TLS 1.3 (port 443/8443) if UDP is blocked by a strict firewall or mobile ISP.
func (c *Client) Handshake(timeout time.Duration) error {
	initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, err := c.buildHandshakeInit()
	if err != nil {
		return err
	}

	mode := c.transportPref
	// If profile explicitly targets a WSS/WS cloud tunnel (or dummy 127.0.0.1:9 UDP), go straight to WSS/TLS immediately!
	if mode == "tls" || (mode == "auto" && (strings.HasPrefix(c.cfg.TLSEndpoint, "wss://") || strings.HasPrefix(c.cfg.TLSEndpoint, "ws://") || strings.HasSuffix(c.cfg.ServerEndpoint, ":9"))) {
		tlsTimeout := timeout
		if tlsTimeout < 10*time.Second {
			tlsTimeout = 10 * time.Second
		}
		primary := strings.TrimSpace(c.cfg.TLSEndpoint)
		if c.endpointOverride != "" && c.transportPref == "tls" {
			primary = c.endpointOverride
		}
		err := c.handshakeTLSFamilies(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, tlsTimeout)
		if err == nil {
			return nil
		}
		// If the advertised hidden path is stale or a proxy mishandles it, try the other
		// manifest endpoint and then the server's compatibility route on the same host.
		lastErr := err
		for _, wsEP := range wsFallbackCandidates(primary, c.wsEndpoint) {
			saved := c.cfg.TLSEndpoint
			c.cfg.TLSEndpoint = wsEP
			wsErr := c.handshakeTLSFamilies(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, ladderWSTimeout)
			c.cfg.TLSEndpoint = saved
			if wsErr == nil {
				c.cfg.TLSEndpoint = wsEP
				return nil
			}
			lastErr = fmt.Errorf("tls: %v; websocket fallback: %w", err, wsErr)
		}
		return lastErr
	}

	udpBudget := timeout
	hasFallback := mode == "auto" && (c.cfg.TLSEndpoint != "" || c.endpointOverride != "" || c.wsEndpoint != "")
	if hasFallback && udpBudget > ladderUDPTimeout {
		udpBudget = ladderUDPTimeout
	}

	udpErr := c.handshakeUDPFamilies(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, udpBudget)
	if udpErr == nil {
		return nil
	}

	if mode == "udp" || (c.cfg.TLSEndpoint == "" && c.wsEndpoint == "") {
		return udpErr
	}

	// Automatic DPI / Firewall Fallback: switch to TLS 1.3 over TCP.
	// NOTE: the 443 candidate is only used when the profile explicitly advertises it. On a
	// standard deployment port 443 belongs to Caddy (admin panel HTTPS), so blindly probing
	// it would just add 3 s of dead wait to every fallback.
	// Fixed ladder: TLS 6 s, hidden WS door 10 s, independent of the outer timeout, so the
	// escalation always completes in ~17 s worst case.
	tlsBudget := ladderTLSTimeout
	if remain := timeout - udpBudget; remain < tlsBudget {
		tlsBudget = remain
	}
	if tlsBudget < 3*time.Second {
		tlsBudget = 3 * time.Second
	}
	wsBudget := ladderWSTimeout

	candidates := c.tlsCandidates()
	var lastTlsErr error
	perCandidate := tlsBudget
	if len(candidates) > 1 {
		perCandidate = tlsBudget / time.Duration(len(candidates))
		if perCandidate < 2500*time.Millisecond {
			perCandidate = 2500 * time.Millisecond
		}
	}
	for _, ep := range candidates {
		saved := c.cfg.TLSEndpoint
		c.cfg.TLSEndpoint = ep
		err := c.handshakeTLSFamilies(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, perCandidate)
		c.cfg.TLSEndpoint = saved
		if err == nil {
			c.cfg.TLSEndpoint = ep // keep the working endpoint for this session
			return nil
		}
		lastTlsErr = err
	}
	// Last resort: the stealth WebSocket tunnel. If its hidden path is rejected, try the
	// compatibility route on the same HTTPS host before giving up.
	for _, wsEP := range wsFallbackCandidates(c.cfg.TLSEndpoint, c.wsEndpoint) {
		saved := c.cfg.TLSEndpoint
		c.cfg.TLSEndpoint = wsEP
		err := c.handshakeTLSFamilies(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, wsBudget)
		c.cfg.TLSEndpoint = saved
		if err == nil {
			c.cfg.TLSEndpoint = wsEP
			return nil
		}
		lastTlsErr = fmt.Errorf("udp: %v; tls: %v; websocket: %w", udpErr, lastTlsErr, err)
	}
	if lastTlsErr == nil {
		lastTlsErr = udpErr
	}
	return lastTlsErr
}

// wsFallbackCandidates returns the advertised WS endpoint followed by the public compatibility
// route for generated /ws/<secret> paths. The caller has already tried primary, and the
// compatibility path is deliberately last so the secret route remains preferred.
func wsFallbackCandidates(primary, advertised string) []string {
	primary = strings.TrimSpace(primary)
	seen := map[string]struct{}{}
	if primary != "" {
		seen[primary] = struct{}{}
	}
	out := make([]string, 0, 3)
	add := func(endpoint string) {
		endpoint = strings.TrimSpace(endpoint)
		if endpoint == "" {
			return
		}
		u, err := url.Parse(endpoint)
		if err != nil || (u.Scheme != "ws" && u.Scheme != "wss") || u.Host == "" {
			return
		}
		if _, exists := seen[endpoint]; exists {
			return
		}
		seen[endpoint] = struct{}{}
		out = append(out, endpoint)
	}
	add(advertised)
	add(publicWSCompatibilityEndpoint(primary))
	add(publicWSCompatibilityEndpoint(advertised))
	return out
}

func publicWSCompatibilityEndpoint(endpoint string) string {
	u, err := url.Parse(strings.TrimSpace(endpoint))
	if err != nil || (u.Scheme != "ws" && u.Scheme != "wss") || u.Host == "" || !strings.HasPrefix(u.Path, "/ws/") {
		return ""
	}
	u.Path = "/api/tunnel/ws"
	u.RawPath = ""
	u.RawQuery = ""
	u.Fragment = ""
	return u.String()
}

// SetWSEndpoint registers the stealth wss:// fallback advertised by the Control Plane.
func (c *Client) SetWSEndpoint(endpoint string) {
	c.wsEndpoint = strings.TrimSpace(endpoint)
}

// tlsCandidates returns the TLS fallback endpoints to try, in order.
//
// Port 443 is added only for the loopback/demo stand, where the tunnel is fronted by Caddy and
// genuinely reachable on 443. On a real deployment 443 serves the admin panel, so probing it
// would add dead waiting time to every UDP fallback instead of helping.
func (c *Client) tlsCandidates() []string {
	primary := c.cfg.TLSEndpoint
	if c.endpointOverride != "" && c.transportPref == "tls" {
		primary = c.endpointOverride
	}
	primary = strings.TrimSpace(primary)
	if primary == "" {
		return nil
	}
	out := []string{primary}
	if strings.Contains(primary, "://") {
		return out // ws:// / wss:// tunnels have exactly one address
	}
	host, port, err := net.SplitHostPort(primary)
	if err != nil || port == "443" {
		return out
	}
	// Only loopback: there Caddy fronts vpn-server for the demo stand, so 443 really does carry
	// our frames. On a public domain 443 belongs to Caddy as an HTTP terminator — it cannot pass
	// our binary frames at all, so probing it would just burn seconds. That case is covered
	// properly by the hidden WebSocket rung, which is plain HTTPS and therefore proxies fine.
	loopback := host == "localhost" || net.ParseIP(host).IsLoopback()
	if !loopback {
		return out // a public IP/DNS name points straight at vpn-server, never at a TLS proxy
	}
	return append(out, net.JoinHostPort(host, "443"))
}

func (c *Client) buildHandshakeInit() (
	*protocol.HandshakeInit,
	*crypto.KeyPair,
	*crypto.KeyPair,
	interface{ Bytes() []byte },
	[]byte,
	error,
) {
	shortIDRaw, err := hex.DecodeString(c.cfg.PeerShortID)
	if err != nil || len(shortIDRaw) != 8 {
		return nil, nil, nil, nil, nil, errors.New("invalid peer_short_id in profile")
	}
	pskBytes, err := hex.DecodeString(c.cfg.PresharedKey)
	if err != nil || len(pskBytes) != crypto.KeySize {
		return nil, nil, nil, nil, nil, errors.New("invalid preshared_key in profile")
	}
	clientStaticKP, err := crypto.KeyPairFromPrivateHex(c.cfg.ClientPrivKey)
	if err != nil {
		return nil, nil, nil, nil, nil, fmt.Errorf("load client private key: %w", err)
	}
	serverStaticPub, err := crypto.ParsePublicKeyHex(c.cfg.ServerPublicKey)
	if err != nil {
		return nil, nil, nil, nil, nil, fmt.Errorf("parse server public key: %w", err)
	}
	clientEph, err := crypto.GenerateKeyPair()
	if err != nil {
		return nil, nil, nil, nil, nil, err
	}

	initPkt := &protocol.HandshakeInit{
		ClientSessionID: c.clientSessionID,
		Timestamp:       time.Now().UTC().UnixNano(),
	}
	copy(initPkt.PeerShortID[:], shortIDRaw)
	copy(initPkt.EphemeralPub[:], clientEph.PublicKey.Bytes())
	_, _ = rand.Read(initPkt.ObfuscationSalt[:])
	if c.cfg.Morphing {
		initPkt.MorphPadding = protocol.GenerateMorphPad()
	}
	initPkt.MAC = crypto.ComputeMAC(pskBytes, initPkt.BytesForMAC())
	return initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, nil
}

func (c *Client) finalizeHandshakeResp(
	initPkt *protocol.HandshakeInit,
	resp *protocol.HandshakeResp,
	clientEph *crypto.KeyPair,
	clientStaticKP *crypto.KeyPair,
	pskBytes []byte,
) error {
	serverStaticPub, err := crypto.ParsePublicKeyHex(c.cfg.ServerPublicKey)
	if err != nil {
		return err
	}
	serverEphPub, err := crypto.ParsePublicKeyBytes(resp.EphemeralPub[:])
	if err != nil {
		return err
	}
	ephShared, err := clientEph.PrivateKey.ECDH(serverEphPub)
	if err != nil {
		return err
	}
	staticShared, err := clientStaticKP.PrivateKey.ECDH(serverStaticPub)
	if err != nil {
		return err
	}

	transcript := append(initPkt.BytesForMAC(), resp.BytesForMAC()...)
	sendKey, recvKey, sendSalt, recvSalt, err := crypto.DeriveSessionKeys(
		ephShared, staticShared, pskBytes, transcript, true,
	)
	if err != nil {
		return err
	}

	respAuthKey := append([]byte(nil), recvKey...)
	respAuthKey = append(respAuthKey, pskBytes...)
	if !crypto.VerifyMAC(respAuthKey, transcript, resp.MAC) {
		return errors.New("server handshake MAC verification failed")
	}

	cipherSess, err := crypto.NewCipherSession(sendKey, recvKey, sendSalt, recvSalt)
	if err != nil {
		return err
	}

	c.cipher = cipherSess
	c.serverSessionID = resp.ServerSessionID
	c.assignedIP = resp.AssignedIP
	c.prefixLen = resp.PrefixLen
	c.mtu = resp.MTU
	c.lastPongNs.Store(time.Now().UnixNano())
	return nil
}

func (c *Client) handshakeUDP(
	initPkt *protocol.HandshakeInit,
	clientEph *crypto.KeyPair,
	clientStaticKP *crypto.KeyPair,
	_ interface{ Bytes() []byte },
	pskBytes []byte,
	timeout time.Duration,
	fam ipFamily,
) error {
	ep := c.udpEndpointInUse()
	var resolvedUDP string
	var err error
	if fam == familyIPv6 {
		resolvedUDP, err = c.resolveIPv6Target(ep, 3*time.Second)
		if err != nil {
			return fmt.Errorf("%w: %v", errSkipFamily, err)
		}
		if resolvedUDP == c.lastDefaultUDPTarget {
			return fmt.Errorf("%w: same address as the default attempt", errSkipFamily)
		}
	} else {
		resolvedUDP, err = resolveHostPortWithFallback(ep, c.resolveHost, 3*time.Second)
		if err != nil {
			return fmt.Errorf("resolve UDP endpoint %q: %w", ep, err)
		}
		c.lastDefaultUDPTarget = resolvedUDP
	}
	raddr, err := net.ResolveUDPAddr("udp", resolvedUDP)
	if err != nil {
		return fmt.Errorf("resolve UDP endpoint %q: %w", resolvedUDP, err)
	}
	udpNetwork := "udp"
	if raddr.IP.To4() == nil {
		udpNetwork = "udp6" // explicit IPv6 socket: fails fast when the device has no IPv6
	}
	udpConn, err := net.ListenUDP(udpNetwork, nil)
	if err != nil {
		return fmt.Errorf("open client UDP socket: %w", err)
	}
	// Same reasoning as on the server: a larger socket buffer absorbs the burst that
	// follows a network re-attach, so a handshake reply is not lost in the queue.
	_, _, _ = tuneUDPSocket(udpConn)

	if c.protectSocket != nil {
		rawConn, err := udpConn.SyscallConn()
		if err != nil {
			_ = udpConn.Close()
			return err
		}
		var protErr error
		_ = rawConn.Control(func(fd uintptr) {
			protErr = c.protectSocket(int(fd))
		})
		if protErr != nil {
			_ = udpConn.Close()
			return fmt.Errorf("protect UDP socket: %w", protErr)
		}
	}

	wireInit := initPkt.Marshal()
	deadline := time.Now().Add(timeout)
	attemptInterval := 500 * time.Millisecond
	respBuf := make([]byte, protocol.MaxPacketSize)

	for time.Now().Before(deadline) {
		if _, err := udpConn.WriteToUDP(wireInit, raddr); err != nil {
			_ = udpConn.Close()
			return err
		}
		waitUntil := time.Now().Add(attemptInterval)
		if waitUntil.After(deadline) {
			waitUntil = deadline
		}
		_ = udpConn.SetReadDeadline(waitUntil)

		n, _, err := udpConn.ReadFromUDP(respBuf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			_ = udpConn.Close()
			return err
		}

		resp, err := protocol.UnmarshalHandshakeResp(respBuf[:n])
		if err != nil || resp.ClientSessionID != c.clientSessionID {
			continue
		}

		if err := c.finalizeHandshakeResp(initPkt, resp, clientEph, clientStaticKP, pskBytes); err != nil {
			_ = udpConn.Close()
			return err
		}

		_ = udpConn.SetReadDeadline(time.Time{})
		c.udpConn = udpConn
		c.serverAddr = raddr
		c.activeTransport = "udp"
		c.activeFamily = familyOfTarget(raddr.String())
		return nil
	}

	_ = udpConn.Close()
	return errors.New("UDP handshake timed out")
}

// tlsPeerIdentity decides the SNI and whether the certificate can be verified.
//   - Real DNS name (e.g. astravpn79.duckdns.org): send it as SNI and verify the chain, so the
//     handshake is byte-for-byte a normal HTTPS handshake for any observer.
//   - Bare IP or empty: no name to present, skip verification (identity is enforced inside).
func tlsPeerIdentity(tlsEP string) (sni string, verify bool) {
	host := tlsEP
	if i := strings.Index(host, "://"); i >= 0 {
		host = host[i+3:]
	}
	if i := strings.IndexAny(host, "/?#"); i >= 0 {
		host = host[:i]
	}
	if h, _, err := net.SplitHostPort(host); err == nil {
		host = h
	}
	host = strings.Trim(host, "[]")
	if host == "" {
		return "", false
	}
	if net.ParseIP(host) != nil {
		return host, false
	}
	return host, true
}

func (c *Client) handshakeTLS(
	initPkt *protocol.HandshakeInit,
	clientEph *crypto.KeyPair,
	clientStaticKP *crypto.KeyPair,
	_ interface{ Bytes() []byte },
	pskBytes []byte,
	timeout time.Duration,
	fam ipFamily,
) error {
	tlsEP := c.tlsEndpointInUse()
	if tlsEP == "" {
		return errors.New("no tls_endpoint configured for TLS fallback")
	}

	dialer := &net.Dialer{
		Timeout: timeout,
	}
	if c.protectSocket != nil {
		dialer.Control = func(_, _ string, rawConn syscall.RawConn) error {
			var protErr error
			if err := rawConn.Control(func(fd uintptr) {
				protErr = c.protectSocket(int(fd))
			}); err != nil {
				return err
			}
			return protErr
		}
	}

	dialTarget, err := c.dialTargetForEndpointFamily(tlsEP, timeout, fam)
	if err != nil {
		if errors.Is(err, errSkipFamily) {
			return err
		}
		return fmt.Errorf("resolve TCP/TLS fallback host: %w", err)
	}
	if fam == familyIPv6 {
		if dialTarget == c.lastDefaultTLSTarget {
			return fmt.Errorf("%w: same address as the default attempt", errSkipFamily)
		}
	} else {
		c.lastDefaultTLSTarget = dialTarget
	}
	rawTCP, err := dialer.Dial("tcp", dialTarget)
	if err != nil {
		return fmt.Errorf("dial TCP/TLS fallback %s: %w", tlsEP, err)
	}

	var streamConn net.Conn
	if strings.HasPrefix(tlsEP, "wss://") || strings.HasPrefix(tlsEP, "ws://") {
		upgraded, err := performWSUpgrade(rawTCP, tlsEP, timeout)
		if err != nil {
			_ = rawTCP.Close()
			return err
		}
		streamConn = upgraded
	} else {
		// Perform TLS 1.3 handshake with browser-like ALPN; inner AstraVPN handshake verifies server
		// static X25519 + PSK. The SNI must be the real hostname whenever we have one: presenting
		// a foreign name (the old hard-coded "cdn.cloudflare-ech.com") while the certificate is a
		// self-signed throwaway is the exact pattern DPI classifies as "not a real website".
		sni, verify := tlsPeerIdentity(tlsEP)
		tlsConn := tls.Client(rawTCP, &tls.Config{
			// With a real Let's Encrypt certificate on a real owned domain we verify it properly;
			// for a bare IP there is nothing to verify against, so the pinned X25519 key + PSK
			// inside the tunnel remain the identity proof.
			InsecureSkipVerify: !verify,
			ServerName:         sni,
			NextProtos:         []string{"h2", "http/1.1"},
			MinVersion:         tls.VersionTLS13,
		})
		_ = tlsConn.SetDeadline(time.Now().Add(timeout))
		if err := tlsConn.Handshake(); err != nil {
			_ = rawTCP.Close()
			// Name the exact address that failed. Without it the notification says only
			// "TLS 1.3 handshake: read tcp ..." and gets truncated on a phone — the user
			// cannot tell the operator's own server (astravpn79:8443) from the throwaway
			// demo mirror (some lhr.life / trycloudflare URL), which are different problems.
			return fmt.Errorf("TLS 1.3 handshake with %s (SNI %s): %w", tlsEP, sni, err)
		}
		streamConn = tlsConn
	}

	fc := newTLSFrameConn(streamConn)
	if err := fc.WriteFrame(initPkt.Marshal()); err != nil {
		_ = fc.Close()
		return err
	}

	respBuf := make([]byte, protocol.MaxPacketSize)
	n, err := fc.ReadFrame(respBuf)
	if err != nil {
		_ = fc.Close()
		return fmt.Errorf("read TLS HandshakeResp: %w", err)
	}

	resp, err := protocol.UnmarshalHandshakeResp(respBuf[:n])
	if err != nil || resp.ClientSessionID != c.clientSessionID {
		_ = fc.Close()
		return errors.New("invalid HandshakeResp over TLS")
	}

	if err := c.finalizeHandshakeResp(initPkt, resp, clientEph, clientStaticKP, pskBytes); err != nil {
		_ = fc.Close()
		return err
	}

	_ = streamConn.SetDeadline(time.Time{})
	c.tlsStream = fc
	c.wsConn, _ = streamConn.(*wsBinaryConn)
	c.activeTransport = "tls"
	c.activeFamily = familyOfTarget(rawTCP.RemoteAddr().String())
	return nil
}

func dialTargetAddr(ep string) string {
	if strings.HasPrefix(ep, "wss://") || strings.HasPrefix(ep, "ws://") {
		if u, err := url.Parse(ep); err == nil {
			if u.Port() != "" {
				return u.Host
			}
			if u.Scheme == "wss" {
				return net.JoinHostPort(u.Hostname(), "443")
			}
			return net.JoinHostPort(u.Hostname(), "80")
		}
	}
	return ep
}

// resolveTCPDialTarget resolves the TCP address used for a TLS/WSS dial through the
// platform-native resolver when one is available. Android's Java preflight uses the
// carrier's DNS configuration; the Go WSS dial must use that same answer rather than
// independently resolving a temporary mirror to a different edge address.
func resolveTCPDialTarget(endpoint string, nativeResolve func(string) string, timeout time.Duration) (string, error) {
	target := dialTargetAddr(endpoint)
	if nativeResolve == nil {
		return target, nil
	}
	return resolveHostPortWithFallback(target, nativeResolve, timeout)
}

// dialTargetForEndpoint temporarily restores the pre-2cc176a WSS hostname-dial behavior
// for a controlled Android A/B test. Direct TLS keeps the native resolver path. If the
// previous hostname-based WSS dial was stable, the public tunnel should survive the same
// idle test with this mode; otherwise this test variant will fail at DNS/dial instead.
func (c *Client) dialTargetForEndpoint(endpoint string, timeout time.Duration) (string, error) {
	if strings.HasPrefix(endpoint, "wss://") || strings.HasPrefix(endpoint, "ws://") {
		return dialTargetAddr(endpoint), nil
	}
	return resolveTCPDialTarget(endpoint, c.resolveHost, timeout)
}

// resolveHostPortWithFallback resolves host:port cleanly across Linux, Desktop, and Android CGO-disabled gomobile builds
// (where /etc/resolv.conf does not exist on Android, causing Go's default resolver to query 127.0.0.1:53 and hang!).
func resolveHostPortWithFallback(hostPort string, nativeResolve func(string) string, timeout time.Duration) (string, error) {
	host, port, err := net.SplitHostPort(hostPort)
	if err != nil {
		return hostPort, nil
	}
	if ip := net.ParseIP(host); ip != nil {
		return hostPort, nil
	}

	// 1. Prefer Android/iOS native OS resolver first (uses carrier/Wi-Fi DNS, Private DNS / DoT, etc.)
	if nativeResolve != nil {
		if resolvedIP := strings.TrimSpace(nativeResolve(host)); resolvedIP != "" && net.ParseIP(resolvedIP) != nil {
			return net.JoinHostPort(resolvedIP, port), nil
		}
	}

	// 2. Fallback to fast public DNS servers over UDP
	publicDNS := []string{"8.8.8.8:53", "1.1.1.1:53", "77.88.8.8:53", "9.9.9.9:53"}
	for _, dnsSrv := range publicDNS {
		srv := dnsSrv
		r := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
				d := net.Dialer{Timeout: 1800 * time.Millisecond}
				return d.DialContext(ctx, "udp", srv)
			},
		}
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		ips, lookupErr := r.LookupIPAddr(ctx, host)
		cancel()
		if lookupErr == nil && len(ips) > 0 {
			for _, cand := range ips {
				if v4 := cand.IP.To4(); v4 != nil {
					return net.JoinHostPort(v4.String(), port), nil
				}
			}
			return net.JoinHostPort(ips[0].IP.String(), port), nil
		}
	}

	// 3. Last-resort system resolver with strict context deadline
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, host)
	if err != nil || len(ips) == 0 {
		return "", fmt.Errorf("cannot resolve %s: %v", host, err)
	}
	return net.JoinHostPort(ips[0].IP.String(), port), nil
}

// pinggyNoSplashHeader asks Pinggy Free to skip its HTML warning/interstitial page.
// That edge response can otherwise appear as ordinary HTTP 200 before the request
// reaches AstraVPN's /ws/<secret> or legacy upgrade handler.
func pinggyNoSplashHeader(host string) string {
	host = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	if host == "pinggy-free.link" || strings.HasSuffix(host, ".pinggy-free.link") ||
		host == "free.pinggy.net" || strings.HasSuffix(host, ".free.pinggy.net") {
		return "X-Pinggy-No-Splash: true\r\n"
	}
	return ""
}

func performWSUpgrade(rawTCP net.Conn, rawURL string, timeout time.Duration) (net.Conn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	conn := rawTCP
	if u.Scheme == "wss" {
		// Verify the certificate against the system roots when the host is a real DNS name.
		// A tunnel hidden inside normal HTTPS must also LOOK normal: verified SNI means the
		// handshake is byte-for-byte what a browser produces against the same domain, so DPI
		// has nothing to latch onto. Bare IP addresses (lab/demo) keep skipping verification.
		var sni string
		host := u.Hostname()
		if net.ParseIP(host) == nil {
			sni = host
		}
		tlsConn := tls.Client(rawTCP, &tls.Config{
			ServerName:         sni,
			NextProtos:         []string{"http/1.1"}, // HTTP/1.1 required for Upgrade: websocket
			MinVersion:         tls.VersionTLS12,
			InsecureSkipVerify: sni == "",
		})
		_ = tlsConn.SetDeadline(time.Now().Add(timeout))
		if err := tlsConn.Handshake(); err != nil {
			return nil, fmt.Errorf("WSS TLS handshake (%s): %w", u.Hostname(), err)
		}
		conn = tlsConn
	} else {
		_ = conn.SetDeadline(time.Now().Add(timeout))
	}

	var keyBytes [16]byte
	_, _ = rand.Read(keyBytes[:])
	wsKey := base64.StdEncoding.EncodeToString(keyBytes[:])
	path := u.RequestURI()
	if path == "" || path == "/" {
		path = "/api/tunnel/ws"
	}

	// Mirror what a real browser sends for `new WebSocket(...)`: Origin, a full Chrome UA and
	// the usual Accept-* headers. A tunnelled upgrade with a truncated header set is itself a
	// fingerprint; the extra ~200 bytes are worth it.
	origin := "https://" + u.Host
	if u.Scheme == "ws" {
		origin = "http://" + u.Host
	}
	reqStr := fmt.Sprintf(
		"GET %s HTTP/1.1\r\n"+
			"Host: %s\r\n"+
			"Connection: Upgrade\r\n"+
			"Pragma: no-cache\r\n"+
			"Cache-Control: no-cache\r\n"+
			"User-Agent: Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36\r\n"+
			"Upgrade: websocket\r\n"+
			"Origin: %s\r\n"+
			"Sec-WebSocket-Version: 13\r\n"+
			"Accept-Encoding: gzip, deflate, br\r\n"+
			"Accept-Language: ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7\r\n"+
			"Sec-WebSocket-Key: %s\r\n"+
			"Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n"+
			"%s"+
			"\r\n",
		path, u.Host, origin, wsKey, pinggyNoSplashHeader(u.Hostname()),
	)
	if _, err := conn.Write([]byte(reqStr)); err != nil {
		return nil, err
	}

	br := bufio.NewReader(conn)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		return nil, fmt.Errorf("read WSS upgrade response: %w", err)
	}
	if !strings.Contains(statusLine, "101") {
		return nil, fmt.Errorf("WSS upgrade rejected: %s", strings.TrimSpace(statusLine))
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			return nil, err
		}
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	var streamReader io.Reader = conn
	if br.Buffered() > 0 {
		streamReader = io.MultiReader(br, conn)
	}
	return newWSBinaryConn(conn, streamReader, true), nil
}

type bufferedConn struct {
	net.Conn
	r io.Reader
}

func (b *bufferedConn) Read(p []byte) (int, error) {
	return b.r.Read(p)
}

// AttachTUN binds or replaces the OS TUN device before StartForwarding is called.
func (c *Client) AttachTUN(dev tun.Device) {
	c.attachMu.Lock()
	c.tunDev = dev
	c.ownsTUN = true
	c.attachMu.Unlock()
}

// currentTUN returns the attached device under the lock, so hot paths never race with
// AttachTUN/Close on a reconnection.
func (c *Client) currentTUN() tun.Device {
	c.attachMu.Lock()
	defer c.attachMu.Unlock()
	return c.tunDev
}

// MTU returns the negotiated or configured tunnel MTU.
func (c *Client) MTU() int {
	if c.mtu >= 1200 {
		return int(c.mtu)
	}
	if c.cfg != nil && c.cfg.MTU >= 1200 {
		return c.cfg.MTU
	}
	return 1360
}

// StartForwarding starts bidirectional TUN <-> (UDP or TLS) packet forwarding and keepalive timers.
func (c *Client) StartForwarding() error {
	if c.cipher == nil {
		return crypto.ErrSessionNotReady
	}
	c.wg.Add(4)
	if c.activeTransport == "tls" {
		go c.tlsReadLoop()
	} else {
		go c.udpReadLoop()
	}
	go c.tunReadLoop()
	go c.keepaliveLoop()
	go c.deathWatchLoop()
	return nil
}

// deathWatchLoop closes the TUN device as soon as the tunnel is declared dead.
//
// This is what makes a reconnection feel instant instead of being noticed a minute later.
// While the TUN stays up, every socket of every app still believes it has a route: Chrome
// sits on an open TCP connection and waits for bytes that will never arrive, so a chat
// stream (arena.ai) fails with "message recovery failed" instead of reconnecting promptly.
// Closing the device makes the kernel fail those sockets immediately with ENETDOWN, and the
// browser re-establishes them the moment the new tunnel is up.
//
// The device is detached first, so Close() in the Android service (which closes its own
// ParcelFileDescriptor) cannot double-close what this loop already handled.
func (c *Client) deathWatchLoop() {
	defer c.wg.Done()
	select {
	case <-c.stopCh:
		return
	case <-c.deadCh:
	}
	c.attachMu.Lock()
	dev := c.tunDev
	owned := c.ownsTUN
	c.tunDev = nil
	c.ownsTUN = false
	c.attachMu.Unlock()
	if dev != nil && owned {
		// Deliberately close it: a dead tunnel must not keep pretending to carry traffic.
		// Say so out loud — "the VPN quietly turned itself off" is otherwise indistinguishable
		// from a crash, and this line is what proves the watchdog did its job.
		log.Printf("Tunnel declared dead after %s of silence — closing TUN so sockets fail fast and reconnect", c.deadAfter)
		_ = dev.Close()
	}
}

// AssignedCIDR returns the IPv4 address and prefix assigned during handshake (e.g. "10.8.0.2/24").
func (c *Client) AssignedCIDR() string {
	return fmt.Sprintf("%s/%d", net.IP(c.assignedIP[:]).String(), c.prefixLen)
}

// AssignedIPBytes returns the 4-byte assigned IPv4 address.
func (c *Client) AssignedIPBytes() [4]byte {
	return c.assignedIP
}

// Stats returns client tunnel RX and TX bytes.
func (c *Client) Stats() (rx, tx uint64) {
	return c.rxBytes.Load(), c.txBytes.Load()
}

// SendKeepalive transmits an encrypted keepalive packet immediately.
func (c *Client) SendKeepalive() error {
	return c.sendControlPacket(protocol.PacketKeepalive)
}

// Close sends an encrypted disconnect notification and shuts down client workers.
func (c *Client) Close() error {
	select {
	case <-c.stopCh:
		return nil
	default:
		if c.cipher != nil {
			_ = c.sendControlPacket(protocol.PacketDisconnect)
		}
		close(c.stopCh)
	}
	if c.udpConn != nil {
		_ = c.udpConn.Close()
	}
	if c.tlsStream != nil {
		_ = c.tlsStream.Close()
	}
	// Detach under the lock and close only a device this client owns.
	//
	// A reconnection on Android establishes the new session BEFORE the old Client is closed
	// (PreHandshake replaces m.client, then the old one is stopped). Closing c.tunDev here
	// unconditionally would grab the device that was just attached to the new session and
	// kill the tunnel that had just come up — the phone would flap: connect, die, reconnect.
	c.attachMu.Lock()
	dev := c.tunDev
	owned := c.ownsTUN
	c.tunDev = nil
	c.ownsTUN = false
	c.attachMu.Unlock()
	if dev != nil && owned {
		_ = dev.Close()
	}
	c.wg.Wait()
	return nil
}

func (c *Client) processInboundWire(raw []byte) {
	hdr, err := protocol.DecodeDataHeader(raw)
	if err != nil || hdr.SessionID != c.clientSessionID {
		return
	}

	plaintext, err := c.cipher.Open(hdr.Seq, raw[:protocol.DataHeaderSize], raw[protocol.DataHeaderSize:])
	if err != nil {
		return
	}
	c.rxBytes.Add(uint64(len(raw)))
	receivedAt := time.Now()
	c.lastPongNs.Store(receivedAt.UnixNano())

	switch hdr.Type {
	case protocol.PacketKeepalive:
		c.recordKeepalivePong(receivedAt)
		return
	case protocol.PacketDisconnect:
		// The server may revoke a session (for example, after expiry or quota enforcement).
		// Do not call Close here: this runs inside udpReadLoop/tlsReadLoop, and Close waits
		// for that same reader in c.wg, deadlocking it before Android can reconnect.
		c.markDead(deadReasonServerDisconnect)
		return
	case protocol.PacketData:
		ipPkt, err := protocol.UnpackInnerPayload(plaintext)
		if err != nil || len(ipPkt) == 0 {
			return
		}
		if dev := c.currentTUN(); dev != nil {
			_, _ = dev.Write(ipPkt)
		}
	}
}

func (c *Client) udpReadLoop() {
	defer c.wg.Done()
	buf := make([]byte, protocol.MaxPacketSize)
	for {
		n, _, err := c.udpConn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-c.stopCh:
				return
			default:
			}
			if isPermanentTransportError(err) {
				c.markDead(deadReasonTransportReadError)
				return
			}
			time.Sleep(10 * time.Millisecond)
			continue
		}
		c.processInboundWire(buf[:n])
		if c.IsDead() {
			return
		}
	}
}

func (c *Client) tlsReadLoop() {
	defer c.wg.Done()
	buf := make([]byte, protocol.MaxPacketSize)
	for {
		n, err := c.tlsStream.ReadFrame(buf)
		if err != nil {
			select {
			case <-c.stopCh:
				return
			default:
			}
			// A TCP/TLS stream cannot be resumed once ReadFrame fails: the old code returned
			// here and left Android showing "ЗАЩИЩЕНО" over a dead tunnel. Report it instead so
			// the service can rebuild the session.
			c.markDead(deadReasonTransportReadError)
			return
		}
		c.processInboundWire(buf[:n])
		if c.IsDead() {
			return
		}
	}
}

// isPermanentTransportError distinguishes "socket is gone" from transient read noise that a
// UDP socket survives (e.g. ICMP port-unreachable surfacing as ECONNREFUSED).
func isPermanentTransportError(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, net.ErrClosed) || errors.Is(err, os.ErrClosed) || errors.Is(err, io.EOF) {
		return true
	}
	return false
}

// markDead latches the dead flag and first cause exactly once, then wakes every watcher.
func (c *Client) markDead(reason uint32) {
	c.deadOnce.Do(func() {
		c.deadReason.Store(reason)
		close(c.deadCh)
	})
}

// DeadReason returns a stable diagnostic label for why the watchdog declared the tunnel dead.
func (c *Client) DeadReason() string {
	switch c.deadReason.Load() {
	case deadReasonServerDisconnect:
		return "server_disconnect"
	case deadReasonTransportReadError:
		return "transport_read_error"
	case deadReasonSilenceTimeout:
		return "watchdog_silence"
	case deadReasonKeepaliveWriteError:
		return "keepalive_write_error"
	default:
		return "none"
	}
}

// IsDead reports whether the tunnel lost its transport and must be rebuilt.
func (c *Client) IsDead() bool {
	select {
	case <-c.deadCh:
		return true
	default:
		return false
	}
}

// DeadCh is closed when the tunnel is declared dead.
func (c *Client) DeadCh() <-chan struct{} {
	return c.deadCh
}

// LastPong returns the time of the last frame (data or pong) received from the server.
func (c *Client) LastPong() time.Time {
	ns := c.lastPongNs.Load()
	if ns == 0 {
		return time.Time{}
	}
	return time.Unix(0, ns)
}

// PingRTTMillis returns the latest round-trip time of an authenticated tunnel keepalive.
// Zero means no keepalive reply has been measured in this session yet.
func (c *Client) PingRTTMillis() int64 {
	return c.lastKeepaliveRTTMillis.Load()
}

func (c *Client) recordKeepalivePong(receivedAt time.Time) {
	sentAt := c.lastKeepaliveSentNs.Swap(0)
	if sentAt == 0 {
		return
	}
	elapsed := receivedAt.UnixNano() - sentAt
	if elapsed <= 0 {
		return
	}
	millis := elapsed / int64(time.Millisecond)
	if millis < 1 {
		millis = 1
	}
	c.lastKeepaliveRTTMillis.Store(millis)
}

func (c *Client) tunReadLoop() {
	defer c.wg.Done()
	dev := c.currentTUN()
	if dev == nil {
		return
	}
	buf := make([]byte, protocol.MaxPacketSize)
	for {
		n, err := dev.Read(buf)
		if err != nil {
			select {
			case <-c.stopCh:
				return
			default:
			}
			if errors.Is(err, io.EOF) || errors.Is(err, os.ErrClosed) {
				return
			}
			if errors.Is(err, syscall.EAGAIN) {
				time.Sleep(5 * time.Millisecond)
				continue
			}
			time.Sleep(10 * time.Millisecond)
			continue
		}
		if n < 20 {
			continue
		}
		_ = c.SendIPPacket(buf[:n])
	}
}

func (c *Client) writeOutboundWire(wire []byte) error {
	if c.activeTransport == "tls" && c.tlsStream != nil {
		if err := c.tlsStream.WriteFrame(wire); err != nil {
			return err
		}
		c.txBytes.Add(uint64(len(wire)))
		return nil
	}
	if c.udpConn == nil {
		return errors.New("UDP socket closed")
	}
	if _, err := c.udpConn.WriteToUDP(wire, c.serverAddr); err != nil {
		return err
	}
	c.txBytes.Add(uint64(len(wire)))
	return nil
}

// SendIPPacket encrypts and transmits a raw IPv4 packet over the active tunnel (UDP or TLS).
func (c *Client) SendIPPacket(ipPkt []byte) error {
	inner, err := protocol.PackInnerPayload(ipPkt, c.cfg.Morphing)
	if err != nil {
		return err
	}
	seq := c.cipher.NextSeq()
	hdr := protocol.DataHeader{
		Version:   protocol.ProtocolVersion,
		Type:      protocol.PacketData,
		SessionID: c.serverSessionID,
		Seq:       seq,
	}
	hdrBytes := hdr.Encode()
	ciphertext := c.cipher.Seal(seq, hdrBytes[:], inner)

	wire := make([]byte, protocol.DataHeaderSize+len(ciphertext))
	copy(wire[0:protocol.DataHeaderSize], hdrBytes[:])
	copy(wire[protocol.DataHeaderSize:], ciphertext)

	return c.writeOutboundWire(wire)
}

func (c *Client) sendControlPacket(pktType byte) error {
	inner, err := protocol.PackInnerPayload(nil, c.cfg.Morphing)
	if err != nil {
		return err
	}
	seq := c.cipher.NextSeq()
	hdr := protocol.DataHeader{
		Version:   protocol.ProtocolVersion,
		Type:      pktType,
		SessionID: c.serverSessionID,
		Seq:       seq,
	}
	hdrBytes := hdr.Encode()
	ciphertext := c.cipher.Seal(seq, hdrBytes[:], inner)

	wire := make([]byte, protocol.DataHeaderSize+len(ciphertext))
	copy(wire[0:protocol.DataHeaderSize], hdrBytes[:])
	copy(wire[protocol.DataHeaderSize:], ciphertext)

	return c.writeOutboundWire(wire)
}

func (c *Client) sendKeepalivePing() error {
	sentAt := time.Now().UnixNano()
	c.lastKeepaliveSentNs.Store(sentAt)
	if err := c.sendControlPacket(protocol.PacketKeepalive); err != nil {
		c.lastKeepaliveSentNs.CompareAndSwap(sentAt, 0)
		return err
	}
	return nil
}

func (c *Client) keepaliveLoop() {
	defer c.wg.Done()
	ticker := time.NewTicker(keepaliveInterval)
	defer ticker.Stop()
	for {
		select {
		case <-c.stopCh:
			return
		case <-c.deadCh:
			return
		case <-ticker.C:
			// Watchdog: the server answers every keepalive with an encrypted pong, and every
			// data frame also refreshes lastPongNs. Silence for deadAfter means the path died
			// (carrier NAT timeout, cell handover, Wi-Fi switch) even though the socket is open.
			if last := c.LastPong(); !last.IsZero() && time.Since(last) > c.deadAfter {
				c.markDead(deadReasonSilenceTimeout)
				return
			}
			// Keep the outer WebSocket hop active too. The encrypted VPN keepalive below is a
			// binary message inside WebSocket; the control ping is a separate protocol layer.
			if c.wsConn != nil {
				var pingPayload [8]byte
				binary.BigEndian.PutUint64(pingPayload[:], uint64(time.Now().UnixNano()))
				if err := c.wsConn.SendPing(pingPayload[:]); err != nil {
					select {
					case <-c.stopCh:
						return
					default:
					}
					c.markDead(deadReasonKeepaliveWriteError)
					return
				}
			}
			if err := c.sendKeepalivePing(); err != nil {
				select {
				case <-c.stopCh:
					return
				default:
				}
				c.markDead(deadReasonKeepaliveWriteError)
				return
			}
		}
	}
}
