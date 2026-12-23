package engine

import (
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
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

const (
	MaxClockSkew   = 90 * time.Second
	SessionIdleTTL = 3 * time.Minute
	HistoryPoints  = 60 // 60 seconds rolling telemetry window
)

// SessionInfo provides live snapshot data for the Admin Panel.
type SessionInfo struct {
	SessionID      uint32    `json:"session_id"`
	PeerID         string    `json:"peer_id"`
	PeerName       string    `json:"peer_name"`
	AssignedIP     string    `json:"assigned_ip"`
	Transport      string    `json:"transport"` // "udp" or "tls"
	RemoteEndpoint string    `json:"remote_endpoint"`
	ConnectedAt    time.Time `json:"connected_at"`
	LastActivityAt time.Time `json:"last_activity_at"`
	SessionBytesRx uint64    `json:"session_bytes_rx"`
	SessionBytesTx uint64    `json:"session_bytes_tx"`
	Morphing       bool      `json:"morphing"`

	// Diagnostic counters. "Tunnel is up but pages break" is answered here, not by guessing:
	// TxDropped > 0 means the server could not hand packets to the carrier interface.
	SessionPacketsRx uint64    `json:"session_packets_rx"`
	SessionPacketsTx uint64    `json:"session_packets_tx"`
	TxDropped        uint64    `json:"tx_dropped"`
	WriteErrors      uint64    `json:"write_errors"`
	LastWriteError   string    `json:"last_write_error,omitempty"`
	LastWriteErrorAt time.Time `json:"last_write_error_at,omitempty"`
}

// ThroughputSample holds a 1-second bandwidth sample for real-time charts.
type ThroughputSample struct {
	Timestamp int64  `json:"ts"`
	RxBps     uint64 `json:"rx_bps"`
	TxBps     uint64 `json:"tx_bps"`
	Active    int    `json:"active_sessions"`
}

// EventLogEntry captures recent security/connection events for the admin console.
type EventLogEntry struct {
	Time    time.Time `json:"time"`
	Level   string    `json:"level"`
	Message string    `json:"message"`
}

type peerSession struct {
	serverSessionID uint32
	clientSessionID uint32
	peerID          string
	peerName        string
	assignedIP      [4]byte
	morphing        bool
	cipher          *crypto.CipherSession

	mu             sync.RWMutex
	transport      string        // "udp" or "tls"
	remoteAddr     *net.UDPAddr  // set when transport == "udp"
	tlsConn        *tlsFrameConn // set when transport == "tls"
	connectedAt    time.Time
	lastActivityAt time.Time

	rxBytes atomic.Uint64
	txBytes atomic.Uint64

	// Per-session packet accounting. Bytes alone cannot answer "did we drop data?":
	// a failing TLS write used to vanish into an ignored error while the session stayed
	// in the maps, so the panel showed a healthy peer that was factually dead.
	rxPackets  atomic.Uint64
	txPackets  atomic.Uint64
	txDropped  atomic.Uint64
	writeErrs  atomic.Uint64
	errMu      sync.Mutex
	lastErr    string
	lastErrAt  time.Time
	lastErrLog time.Time
}

// noteWriteError records a transport write failure and logs it, at most once per 10 s per
// session, so journalctl has evidence but a broken link cannot flood the log.
func (ps *peerSession) noteWriteError(s *Server, err error) {
	if err == nil {
		return
	}
	ps.writeErrs.Add(1)
	now := time.Now()
	ps.errMu.Lock()
	ps.lastErr = err.Error()
	ps.lastErrAt = now
	shouldLog := now.Sub(ps.lastErrLog) > 10*time.Second
	if shouldLog {
		ps.lastErrLog = now
	}
	ps.errMu.Unlock()
	if shouldLog {
		s.addEvent("WARN", fmt.Sprintf("Transport write failed for peer %q (%s): %v",
			ps.peerName, net.IP(ps.assignedIP[:]).String(), err))
	}
}

// writeErrorSnapshot returns the last write error and packet counters for the panel.
func (ps *peerSession) writeErrorSnapshot() (msg string, at time.Time) {
	ps.errMu.Lock()
	defer ps.errMu.Unlock()
	return ps.lastErr, ps.lastErrAt
}

func (ps *peerSession) endpointInfo() (transport, endpoint string) {
	ps.mu.RLock()
	defer ps.mu.RUnlock()
	if ps.transport == "tls" && ps.tlsConn != nil {
		return "tls", ps.tlsConn.RemoteAddrString()
	}
	if ps.remoteAddr != nil {
		return "udp", ps.remoteAddr.String()
	}
	return ps.transport, ""
}

func (ps *peerSession) touchUDP(addr *net.UDPAddr) {
	ps.mu.Lock()
	ps.transport = "udp"
	if addr != nil {
		ps.remoteAddr = addr
	}
	ps.lastActivityAt = time.Now().UTC()
	ps.mu.Unlock()
}

func (ps *peerSession) touchTLS(fc *tlsFrameConn) {
	ps.mu.Lock()
	ps.transport = "tls"
	if fc != nil {
		ps.tlsConn = fc
	}
	ps.lastActivityAt = time.Now().UTC()
	ps.mu.Unlock()
}

func (ps *peerSession) lastSeen() time.Time {
	ps.mu.RLock()
	defer ps.mu.RUnlock()
	return ps.lastActivityAt
}

// Server is the core AstraVPN Dual-Transport (UDP + TCP/TLS 1.3) + TUN engine.
type Server struct {
	store          *store.Store
	staticKeys     *crypto.KeyPair
	tunDev         tun.Device
	tunMode        string // "kernel-tun" or "virtual-tun"
	udpConn        *net.UDPConn
	tlsListener    net.Listener
	tlsCertName    string
	tlsCertAltName []string
	// tlsConfig is the live config of the fallback listener; rotating its Certificates swaps
	// the certificate for NEW connections while existing tunnels keep running untouched.
	tlsConfig   *tls.Config
	tlsCertFile string
	// hsReplay remembers recently accepted handshake inits (see hsreplay.go).
	hsReplay   *handshakeReplayCache
	tlsKeyFile string
	tlsMu      sync.Mutex
	gatewayIP  [4]byte
	prefixLen  uint16
	startedAt  time.Time

	mu          sync.RWMutex
	bySessionID map[uint32]*peerSession
	byVirtualIP map[[4]byte]*peerSession
	byPeerID    map[string]*peerSession

	totalRx atomic.Uint64
	totalTx atomic.Uint64
	prevRx  uint64
	prevTx  uint64

	histMu  sync.RWMutex
	history []ThroughputSample

	logMu  sync.RWMutex
	events []EventLogEntry

	stopCh chan struct{}
	wg     sync.WaitGroup
}

// NewServer initializes the VPN tunnel engine bound to a UDP socket and TUN device using store's static keypair.
func NewServer(st *store.Store, udpListenAddr string, tunDev tun.Device, tunMode string) (*Server, error) {
	settings := st.GetSettings()
	kp, err := crypto.KeyPairFromPrivateHex(settings.PrivateKeyHex)
	if err != nil {
		return nil, fmt.Errorf("load server private key: %w", err)
	}
	return NewServerWithKeyPair(st, kp, udpListenAddr, tunDev, tunMode)
}

// NewServerWithKeyPair initializes the VPN tunnel engine with an explicit node X25519 KeyPair (used by remote vpn-node agents).
func NewServerWithKeyPair(st *store.Store, kp *crypto.KeyPair, udpListenAddr string, tunDev tun.Device, tunMode string) (*Server, error) {
	settings := st.GetSettings()

	prefix, err := netip.ParsePrefix(settings.SubnetCIDR)
	if err != nil || !prefix.Addr().Is4() {
		return nil, fmt.Errorf("invalid server IPv4 subnet %q", settings.SubnetCIDR)
	}

	udpConn, err := listenUDPAddr(udpListenAddr)
	if err != nil {
		return nil, err
	}
	// Большие буферы сокета: на дефолтном rmem_max (~208 КБ) пачка пакетов во время
	// реаттача мобильной сети или короткого пика CPU переполняет очередь, и теряется
	// ровно то, что больнее всего — ответ на handshake или keepalive.
	udpRxBuf, udpTxBuf, udpBufErr := tuneUDPSocket(udpConn)

	srv := &Server{
		store:       st,
		staticKeys:  kp,
		tunDev:      tunDev,
		tunMode:     tunMode,
		udpConn:     udpConn,
		gatewayIP:   prefix.Addr().As4(),
		prefixLen:   uint16(prefix.Bits()),
		startedAt:   time.Now().UTC(),
		bySessionID: make(map[uint32]*peerSession),
		byVirtualIP: make(map[[4]byte]*peerSession),
		byPeerID:    make(map[string]*peerSession),
		history:     make([]ThroughputSample, 0, HistoryPoints),
		events:      make([]EventLogEntry, 0, 100),
		stopCh:      make(chan struct{}),
		hsReplay:    newHandshakeReplayCache(),
	}

	srv.addEvent("INFO", fmt.Sprintf("AstraVPN Engine started on UDP %s (interface %s [%s], gateway %s)",
		udpConn.LocalAddr().String(), tunDev.Name(), tunMode, prefix.Addr().String()))
	srv.logUDPBufferSizing(udpRxBuf, udpTxBuf, udpBufErr)
	return srv, nil
}

// logUDPBufferSizing reports the socket buffers the kernel actually granted.
// Linux doubles the requested value for internal accounting, so a healthy line looks like
// ~8 MB for a 4 MiB request. A small number means net.core.rmem_max is the ceiling.
func (s *Server) logUDPBufferSizing(rx, tx int, err error) {
	if err != nil {
		s.addEvent("WARN", fmt.Sprintf("UDP socket buffer tuning failed: %v (туннель работает, но при всплесках трафика возможны потери)", err))
		return
	}
	if rx > 0 && tx > 0 && (rx < udpBufMinWanted || tx < udpBufMinWanted) {
		s.addEvent("WARN", fmt.Sprintf("UDP socket buffers small: rcv=%d B, snd=%d B — поднимите net.core.rmem_max/wmem_max до 4194304", rx, tx))
		return
	}
	s.addEvent("INFO", fmt.Sprintf("UDP socket buffers: rcv=%d B, snd=%d B", rx, tx))
}

// Start launches the UDP reader, TUN reader, and background housekeeping goroutines.
func (s *Server) Start() {
	s.wg.Add(3)
	go s.udpReadLoop()
	go s.tunReadLoop()
	go s.housekeepingLoop()
}

// Close gracefully stops the VPN server and closes sockets/interfaces.
func (s *Server) Close() error {
	select {
	case <-s.stopCh:
		return nil
	default:
		close(s.stopCh)
	}
	_ = s.udpConn.Close()
	if s.tlsListener != nil {
		_ = s.tlsListener.Close()
	}
	_ = s.tunDev.Close()
	s.wg.Wait()
	_ = s.store.FlushTraffic()
	return nil
}

// UDPAddr returns the bound local UDP address.
func (s *Server) UDPAddr() string {
	return s.udpConn.LocalAddr().String()
}

// InterfaceInfo returns TUN name, mode, and uptime.
func (s *Server) InterfaceInfo() (name string, mode string, startedAt time.Time) {
	return s.tunDev.Name(), s.tunMode, s.startedAt
}

// TotalTraffic returns cumulative server-wide RX/TX bytes since engine start.
func (s *Server) TotalTraffic() (rx, tx uint64) {
	return s.totalRx.Load(), s.totalTx.Load()
}

// KickPeer immediately terminates any active tunnel session for peerID.
func (s *Server) KickPeer(peerID string, reason string) {
	s.mu.Lock()
	sess, ok := s.byPeerID[peerID]
	if ok {
		delete(s.byPeerID, peerID)
		delete(s.bySessionID, sess.serverSessionID)
		delete(s.byVirtualIP, sess.assignedIP)
	}
	s.mu.Unlock()

	if ok {
		// Best-effort encrypted disconnect notice
		s.sendControlPacket(sess, protocol.PacketDisconnect)
		s.addEvent("WARN", fmt.Sprintf("Disconnected peer %s (%s): %s", sess.peerName, net.IP(sess.assignedIP[:]).String(), reason))
	}
}

// ActiveSessions returns snapshots of currently connected peers.
func (s *Server) ActiveSessions() []SessionInfo {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]SessionInfo, 0, len(s.bySessionID))
	for _, sess := range s.bySessionID {
		tr, ep := sess.endpointInfo()
		lastErr, lastErrAt := sess.writeErrorSnapshot()
		out = append(out, SessionInfo{
			SessionID:        sess.serverSessionID,
			PeerID:           sess.peerID,
			PeerName:         sess.peerName,
			AssignedIP:       net.IP(sess.assignedIP[:]).String(),
			Transport:        tr,
			RemoteEndpoint:   ep,
			ConnectedAt:      sess.connectedAt,
			LastActivityAt:   sess.lastSeen(),
			SessionBytesRx:   sess.rxBytes.Load(),
			SessionBytesTx:   sess.txBytes.Load(),
			Morphing:         sess.morphing,
			SessionPacketsRx: sess.rxPackets.Load(),
			SessionPacketsTx: sess.txPackets.Load(),
			TxDropped:        sess.txDropped.Load(),
			WriteErrors:      sess.writeErrs.Load(),
			LastWriteError:   lastErr,
			LastWriteErrorAt: lastErrAt,
		})
	}
	return out
}

// IsPeerOnline checks if peerID currently has a live tunnel session.
func (s *Server) IsPeerOnline(peerID string) (bool, *SessionInfo) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	sess, ok := s.byPeerID[peerID]
	if !ok {
		return false, nil
	}
	tr, ep := sess.endpointInfo()
	lastErr, lastErrAt := sess.writeErrorSnapshot()
	info := &SessionInfo{
		SessionID:        sess.serverSessionID,
		PeerID:           sess.peerID,
		PeerName:         sess.peerName,
		AssignedIP:       net.IP(sess.assignedIP[:]).String(),
		Transport:        tr,
		RemoteEndpoint:   ep,
		ConnectedAt:      sess.connectedAt,
		LastActivityAt:   sess.lastSeen(),
		SessionBytesRx:   sess.rxBytes.Load(),
		SessionBytesTx:   sess.txBytes.Load(),
		Morphing:         sess.morphing,
		SessionPacketsRx: sess.rxPackets.Load(),
		SessionPacketsTx: sess.txPackets.Load(),
		TxDropped:        sess.txDropped.Load(),
		WriteErrors:      sess.writeErrs.Load(),
		LastWriteError:   lastErr,
		LastWriteErrorAt: lastErrAt,
	}
	return true, info
}

// TelemetryHistory returns rolling 1-second bandwidth samples.
func (s *Server) TelemetryHistory() []ThroughputSample {
	s.histMu.RLock()
	defer s.histMu.RUnlock()
	cp := make([]ThroughputSample, len(s.history))
	copy(cp, s.history)
	return cp
}

// RecentEvents returns recent audit/tunnel log entries (newest first).
func (s *Server) RecentEvents() []EventLogEntry {
	s.logMu.RLock()
	defer s.logMu.RUnlock()
	out := make([]EventLogEntry, len(s.events))
	for i := range s.events {
		out[i] = s.events[len(s.events)-1-i]
	}
	return out
}

func (s *Server) addEvent(level, msg string) {
	log.Printf("[%s] %s", level, msg)
	s.logMu.Lock()
	defer s.logMu.Unlock()
	if len(s.events) >= 100 {
		s.events = s.events[1:]
	}
	s.events = append(s.events, EventLogEntry{
		Time:    time.Now().UTC(),
		Level:   level,
		Message: msg,
	})
}

func (s *Server) udpReadLoop() {
	defer s.wg.Done()
	buf := make([]byte, protocol.MaxPacketSize)
	for {
		n, raddr, err := s.udpConn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-s.stopCh:
				return
			default:
				continue
			}
		}
		if n < 2 {
			continue
		}
		pkt := make([]byte, n)
		copy(pkt, buf[:n])

		if pkt[0] != protocol.ProtocolVersion {
			continue // Silently drop unknown probes (anti-probing stealth)
		}

		switch pkt[1] {
		case protocol.PacketHandshakeInit:
			s.handleHandshakeInit(pkt, raddr)
		case protocol.PacketData, protocol.PacketKeepalive, protocol.PacketDisconnect:
			s.handleEncryptedPacket(pkt, raddr)
		}
	}
}

func (s *Server) handleHandshakeInit(raw []byte, raddr *net.UDPAddr) {
	s.processHandshake(raw, "udp", raddr, nil)
}

func (s *Server) handleHandshakeInitStream(raw []byte, fc *tlsFrameConn) {
	s.processHandshake(raw, "tls", nil, fc)
}

func (s *Server) processHandshake(raw []byte, transport string, raddr *net.UDPAddr, fc *tlsFrameConn) {
	remoteLabel := ""
	if raddr != nil {
		remoteLabel = raddr.String()
	} else if fc != nil {
		remoteLabel = fc.RemoteAddrString()
	}

	initPkt, err := protocol.UnmarshalHandshakeInit(raw)
	if err != nil {
		return // Silent drop against active probing
	}
	if err := initPkt.ValidateTimestamp(MaxClockSkew); err != nil {
		s.addEvent("WARN", fmt.Sprintf("Rejected handshake from %s (%s): timestamp skew", remoteLabel, transport))
		return
	}

	peer, found := s.store.LookupByShortID(initPkt.PeerShortID)
	if !found {
		return // Silent drop when ShortID is unknown
	}

	pskBytes, err := hex.DecodeString(peer.PresharedKeyHex)
	if err != nil || len(pskBytes) != crypto.KeySize {
		return
	}

	// Verify PSK HMAC before performing expensive curve operations
	if !crypto.VerifyMAC(pskBytes, initPkt.BytesForMAC(), initPkt.MAC) {
		s.addEvent("WARN", fmt.Sprintf("Rejected handshake for peer %s from %s: invalid PSK MAC", peer.Name, remoteLabel))
		return
	}

	if allowed, reason := peer.IsAllowed(); !allowed {
		s.addEvent("WARN", fmt.Sprintf("Blocked connection for peer %s (%s): %s", peer.Name, remoteLabel, reason))
		return
	}

	// Replay protection: the MAC is already verified, so only genuine inits reach the cache.
	replayKey := transport + ":" + remoteLabel
	if s.hsReplay != nil {
		switch decision, cached := s.hsReplay.begin(initPkt.MAC, replayKey); decision {
		case hsResend:
			// The client retransmitted its init because the response was slow or lost: repeat
			// the original response instead of creating a second session with different keys.
			if transport == "tls" && fc != nil {
				_ = fc.WriteFrame(cached)
			} else if raddr != nil {
				_, _ = s.udpConn.WriteToUDP(cached, raddr)
			}
			return
		case hsDrop:
			s.addEvent("WARN", fmt.Sprintf("Dropped replayed handshake for peer %s from %s (%s)", peer.Name, remoteLabel, transport))
			return
		}
	}

	clientStaticPub, err := crypto.ParsePublicKeyHex(peer.PublicKeyHex)
	if err != nil {
		return
	}
	clientEphPub, err := crypto.ParsePublicKeyBytes(initPkt.EphemeralPub[:])
	if err != nil {
		return
	}

	serverEph, err := crypto.GenerateKeyPair()
	if err != nil {
		return
	}

	// Dual ECDH: Ephemeral-Ephemeral (PFS) + Static-Static (Mutual Identity Binding)
	ephShared, err := serverEph.PrivateKey.ECDH(clientEphPub)
	if err != nil {
		return
	}
	staticShared, err := s.staticKeys.PrivateKey.ECDH(clientStaticPub)
	if err != nil {
		return
	}

	addr4, err := netip.ParseAddr(peer.AssignedIP)
	if err != nil || !addr4.Is4() {
		return
	}
	assignedIP := addr4.As4()
	settings := s.store.GetSettings()

	serverSessionID, err := s.allocateSessionID()
	if err != nil {
		return
	}

	resp := &protocol.HandshakeResp{
		ClientSessionID: initPkt.ClientSessionID,
		ServerSessionID: serverSessionID,
		AssignedIP:      assignedIP,
		PrefixLen:       s.prefixLen,
		MTU:             uint16(settings.MTU),
	}
	copy(resp.EphemeralPub[:], serverEph.PublicKey.Bytes())
	if peer.MorphingEnabled {
		resp.MorphPadding = protocol.GenerateMorphPad()
	}

	// Transcript binds both handshake messages into HKDF salt
	transcript := append(initPkt.BytesForMAC(), resp.BytesForMAC()...)
	sendKey, recvKey, sendSalt, recvSalt, err := crypto.DeriveSessionKeys(
		ephShared, staticShared, pskBytes, transcript, false,
	)
	if err != nil {
		return
	}

	// Authenticate response using derived sendKey + PSK
	respAuthKey := append([]byte(nil), sendKey...)
	respAuthKey = append(respAuthKey, pskBytes...)
	resp.MAC = crypto.ComputeMAC(respAuthKey, transcript)

	cipherSess, err := crypto.NewCipherSession(sendKey, recvKey, sendSalt, recvSalt)
	if err != nil {
		return
	}

	now := time.Now().UTC()
	newSess := &peerSession{
		serverSessionID: serverSessionID,
		clientSessionID: initPkt.ClientSessionID,
		peerID:          peer.ID,
		peerName:        peer.Name,
		assignedIP:      assignedIP,
		morphing:        peer.MorphingEnabled,
		cipher:          cipherSess,
		transport:       transport,
		remoteAddr:      raddr,
		tlsConn:         fc,
		connectedAt:     now,
		lastActivityAt:  now,
	}

	s.mu.Lock()
	if old, exists := s.byPeerID[peer.ID]; exists {
		delete(s.bySessionID, old.serverSessionID)
		delete(s.byVirtualIP, old.assignedIP)
	}
	s.bySessionID[serverSessionID] = newSess
	s.byVirtualIP[assignedIP] = newSess
	s.byPeerID[peer.ID] = newSess
	s.mu.Unlock()

	respWire := resp.Marshal()
	if s.hsReplay != nil {
		s.hsReplay.finish(initPkt.MAC, respWire)
	}
	if transport == "tls" && fc != nil {
		_ = fc.WriteFrame(respWire)
	} else if raddr != nil {
		_, _ = s.udpConn.WriteToUDP(respWire, raddr)
	}
	s.store.RecordHandshake(peer.ID, fmt.Sprintf("%s://%s", transport, remoteLabel))
	s.addEvent("INFO", fmt.Sprintf("Peer %q authenticated via %s (%s) -> VIP %s (session 0x%08x)",
		peer.Name, strings.ToUpper(transport), remoteLabel, peer.AssignedIP, serverSessionID))
}

func (s *Server) allocateSessionID() (uint32, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for i := 0; i < 32; i++ {
		var b [4]byte
		if _, err := rand.Read(b[:]); err != nil {
			return 0, err
		}
		id := binary.BigEndian.Uint32(b[:])
		if id != 0 {
			if _, used := s.bySessionID[id]; !used {
				return id, nil
			}
		}
	}
	return 0, errors.New("failed to allocate session ID")
}

func (s *Server) handleEncryptedPacket(raw []byte, raddr *net.UDPAddr) {
	s.processEncryptedPacket(raw, "udp", raddr, nil)
}

func (s *Server) handleEncryptedPacketStream(raw []byte, fc *tlsFrameConn) {
	s.processEncryptedPacket(raw, "tls", nil, fc)
}

func (s *Server) processEncryptedPacket(raw []byte, transport string, raddr *net.UDPAddr, fc *tlsFrameConn) {
	hdr, err := protocol.DecodeDataHeader(raw)
	if err != nil {
		return
	}

	s.mu.RLock()
	sess, ok := s.bySessionID[hdr.SessionID]
	s.mu.RUnlock()
	if !ok {
		return
	}

	plaintext, err := sess.cipher.Open(hdr.Seq, raw[:protocol.DataHeaderSize], raw[protocol.DataHeaderSize:])
	if err != nil {
		return // Invalid AEAD tag or replay packet
	}

	// Seamless roaming (NAT rebinding / UDP <-> TLS fallback): update active transport endpoint after AEAD verification
	if transport == "tls" {
		sess.touchTLS(fc)
	} else {
		sess.touchUDP(raddr)
	}

	wireLen := uint64(len(raw))
	sess.rxBytes.Add(wireLen)
	sess.rxPackets.Add(1)
	s.totalRx.Add(wireLen)
	if !s.store.AddTraffic(sess.peerID, wireLen, 0) {
		s.KickPeer(sess.peerID, "quota or expiration limit reached")
		return
	}

	switch hdr.Type {
	case protocol.PacketKeepalive:
		// Reply with encrypted keepalive pong so client knows tunnel is healthy
		s.sendControlPacket(sess, protocol.PacketKeepalive)
		return
	case protocol.PacketDisconnect:
		s.mu.Lock()
		delete(s.bySessionID, sess.serverSessionID)
		delete(s.byVirtualIP, sess.assignedIP)
		if cur, exists := s.byPeerID[sess.peerID]; exists && cur.serverSessionID == sess.serverSessionID {
			delete(s.byPeerID, sess.peerID)
		}
		s.mu.Unlock()
		s.addEvent("INFO", fmt.Sprintf("Peer %q disconnected gracefully", sess.peerName))
		return
	case protocol.PacketData:
		ipPkt, err := protocol.UnpackInnerPayload(plaintext)
		if err != nil || len(ipPkt) < 20 {
			return
		}
		// Enforce anti-spoofing source IP filter: peer may only emit packets with its assigned VIP
		srcIP, dstIP, isV4 := protocol.ExtractIPv4Addresses(ipPkt)
		if !isV4 || srcIP != sess.assignedIP {
			return
		}

		// Peer-to-peer intra-VPN routing if destination belongs to another connected peer
		s.mu.RLock()
		dstPeerSess, isPeerDst := s.byVirtualIP[dstIP]
		s.mu.RUnlock()
		if isPeerDst {
			s.encryptAndSendIP(dstPeerSess, ipPkt)
			return
		}

		// Otherwise inject into server TUN interface (kernel routes / NATs to internet or local gateway)
		_, _ = s.tunDev.Write(ipPkt)
	}
}

func (s *Server) tunReadLoop() {
	defer s.wg.Done()
	buf := make([]byte, protocol.MaxPacketSize)
	for {
		n, err := s.tunDev.Read(buf)
		if err != nil {
			select {
			case <-s.stopCh:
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
		ipPkt := buf[:n]
		_, dstIP, isV4 := protocol.ExtractIPv4Addresses(ipPkt)
		if !isV4 {
			continue
		}

		s.mu.RLock()
		sess, ok := s.byVirtualIP[dstIP]
		s.mu.RUnlock()
		if !ok {
			continue
		}

		s.encryptAndSendIP(sess, ipPkt)
	}
}

func (s *Server) sendWireToSession(sess *peerSession, wire []byte) error {
	sess.mu.RLock()
	tr := sess.transport
	raddr := sess.remoteAddr
	fc := sess.tlsConn
	sess.mu.RUnlock()

	if tr == "tls" && fc != nil {
		return fc.WriteFrame(wire)
	}
	if raddr == nil {
		return errors.New("missing remote UDP address")
	}
	_, err := s.udpConn.WriteToUDP(wire, raddr)
	return err
}

func (s *Server) encryptAndSendIP(sess *peerSession, ipPkt []byte) {
	inner, err := protocol.PackInnerPayload(ipPkt, sess.morphing)
	if err != nil {
		sess.txDropped.Add(1)
		sess.noteWriteError(s, err)
		return
	}
	seq := sess.cipher.NextSeq()
	hdr := protocol.DataHeader{
		Version:   protocol.ProtocolVersion,
		Type:      protocol.PacketData,
		SessionID: sess.clientSessionID,
		Seq:       seq,
	}
	hdrBytes := hdr.Encode()
	ciphertext := sess.cipher.Seal(seq, hdrBytes[:], inner)

	wire := make([]byte, protocol.DataHeaderSize+len(ciphertext))
	copy(wire[0:protocol.DataHeaderSize], hdrBytes[:])
	copy(wire[protocol.DataHeaderSize:], ciphertext)

	if err := s.sendWireToSession(sess, wire); err != nil {
		// Do not swallow this. A failing TLS write (dead peer, 8 s write deadline) used to be
		// silent: the session stayed in the maps and the panel showed a healthy peer while every
		// packet was thrown away. Count it, log it, and let the idle sweep reap the session.
		sess.txDropped.Add(1)
		sess.noteWriteError(s, err)
		return
	}
	wireLen := uint64(len(wire))
	sess.txBytes.Add(wireLen)
	sess.txPackets.Add(1)
	s.totalTx.Add(wireLen)
	if !s.store.AddTraffic(sess.peerID, 0, wireLen) {
		s.KickPeer(sess.peerID, "quota or expiration limit reached")
	}
}

func (s *Server) sendControlPacket(sess *peerSession, pktType byte) {
	inner, err := protocol.PackInnerPayload(nil, sess.morphing)
	if err != nil {
		return
	}
	seq := sess.cipher.NextSeq()
	hdr := protocol.DataHeader{
		Version:   protocol.ProtocolVersion,
		Type:      pktType,
		SessionID: sess.clientSessionID,
		Seq:       seq,
	}
	hdrBytes := hdr.Encode()
	ciphertext := sess.cipher.Seal(seq, hdrBytes[:], inner)

	wire := make([]byte, protocol.DataHeaderSize+len(ciphertext))
	copy(wire[0:protocol.DataHeaderSize], hdrBytes[:])
	copy(wire[protocol.DataHeaderSize:], ciphertext)

	if err := s.sendWireToSession(sess, wire); err != nil {
		// A dropped pong is exactly what makes the client's watchdog declare the tunnel dead
		// and rebuild it — so a silent loss here shows up as "reconnect" on the phone.
		sess.txDropped.Add(1)
		sess.noteWriteError(s, err)
		return
	}
	sess.txPackets.Add(1)
}

func (s *Server) housekeepingLoop() {
	defer s.wg.Done()
	sampleTicker := time.NewTicker(1 * time.Second)
	cleanupTicker := time.NewTicker(10 * time.Second)
	defer sampleTicker.Stop()
	defer cleanupTicker.Stop()

	for {
		select {
		case <-s.stopCh:
			return
		case now := <-sampleTicker.C:
			curRx := s.totalRx.Load()
			curTx := s.totalTx.Load()
			dRx := curRx - s.prevRx
			dTx := curTx - s.prevTx
			s.prevRx = curRx
			s.prevTx = curTx

			s.mu.RLock()
			active := len(s.bySessionID)
			s.mu.RUnlock()

			s.histMu.Lock()
			if len(s.history) >= HistoryPoints {
				s.history = s.history[1:]
			}
			s.history = append(s.history, ThroughputSample{
				Timestamp: now.Unix(),
				RxBps:     dRx,
				TxBps:     dTx,
				Active:    active,
			})
			s.histMu.Unlock()

		case <-cleanupTicker.C:
			_ = s.store.FlushTraffic()
			cutoff := time.Now().UTC().Add(-SessionIdleTTL)
			var expired []*peerSession

			s.mu.Lock()
			for id, sess := range s.bySessionID {
				if sess.lastSeen().Before(cutoff) {
					expired = append(expired, sess)
					delete(s.bySessionID, id)
					delete(s.byVirtualIP, sess.assignedIP)
					if cur, ok := s.byPeerID[sess.peerID]; ok && cur.serverSessionID == id {
						delete(s.byPeerID, sess.peerID)
					}
				}
			}
			s.mu.Unlock()

			for _, sess := range expired {
				s.addEvent("INFO", fmt.Sprintf("Session expired for idle peer %q (%s)",
					sess.peerName, net.IP(sess.assignedIP[:]).String()))
			}
		}
	}
}
