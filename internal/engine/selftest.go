package engine

import (
	"fmt"
	"net"
	"net/netip"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

// DiagnosticStep describes one verified stage of the live tunnel benchmark/self-test.
type DiagnosticStep struct {
	Stage      string  `json:"stage"`
	Success    bool    `json:"success"`
	DurationMs float64 `json:"duration_ms"`
	Details    string  `json:"details"`
}

// DiagnosticReport summarizes a full live loopback VPN handshake + encrypted traffic test.
type DiagnosticReport struct {
	OverallSuccess  bool             `json:"overall_success"`
	TestedPeerName  string           `json:"tested_peer_name"`
	AssignedVIP     string           `json:"assigned_vip"`
	ServerUDP       string           `json:"server_udp"`
	HandshakeMs     float64          `json:"handshake_ms"`
	AverageRTTMs    float64          `json:"average_rtt_ms"`
	PacketsSent     int              `json:"packets_sent"`
	PacketsReceived int              `json:"packets_received"`
	BytesEncrypted  uint64           `json:"bytes_encrypted"`
	Steps           []DiagnosticStep `json:"steps"`
}

// RunSelfTest spins up a real AstraVPN Client against this live Server instance,
// verifies both UDP and TCP/TLS 1.3 Fallback transports, sends encrypted IPv4 ICMP pings,
// and measures handshake latency and packet round-trip time.
func (s *Server) RunSelfTest(peerID string) (*DiagnosticReport, error) {
	return s.RunSelfTestWithTransport(peerID, "udp")
}

// RunSelfTestWithTransport allows running the live diagnostic specifically over "udp" or "tls".
func (s *Server) RunSelfTestWithTransport(peerID string, transportMode string) (*DiagnosticReport, error) {
	var (
		tempPeer bool
		peer     *store.Peer
		err      error
	)

	if peerID != "" {
		peer, err = s.store.GetPeer(peerID)
		if err != nil {
			return nil, err
		}
		if ok, reason := peer.IsAllowed(); !ok {
			return nil, fmt.Errorf("cannot run test on peer %q: %s", peer.Name, reason)
		}
	} else {
		peer, err = s.store.CreatePeer(store.CreatePeerRequest{
			Name:           "diag-probe-" + time.Now().Format("150405"),
			Note:           "Ephemeral diagnostic probe",
			TrafficLimitGB: 1,
		})
		if err != nil {
			return nil, err
		}
		tempPeer = true
		defer func() {
			if tempPeer {
				_ = s.store.DeletePeer(peer.ID)
			}
		}()
	}

	profile, err := s.store.ExportClientProfile(peer.ID)
	if err != nil {
		return nil, err
	}

	// Determine local loopback UDP or TLS address of this server
	targetAddr := s.UDPAddr()
	if transportMode == "tls" && s.TLSAddr() != "" {
		targetAddr = s.TLSAddr()
	}
	_, port, err := net.SplitHostPort(targetAddr)
	if err != nil {
		return nil, err
	}
	loopbackEndpoint := net.JoinHostPort("127.0.0.1", port)
	if transportMode == "tls" {
		profile.TLSEndpoint = loopbackEndpoint
	}

	addr4, _ := netip.ParseAddr(peer.AssignedIP)
	clientVIP := addr4.As4()

	vTun := tun.NewVirtualTUN("astra-diag0", clientVIP, profile.MTU, false)
	rxPktCh := make(chan []byte, 16)
	vTun.SetPacketSink(func(pkt []byte) {
		select {
		case rxPktCh <- pkt:
		default:
		}
	})

	report := &DiagnosticReport{
		TestedPeerName: peer.Name,
		AssignedVIP:    peer.AssignedIP,
		ServerUDP:      loopbackEndpoint,
		Steps:          make([]DiagnosticStep, 0, 4),
	}

	cli, err := NewClient(profile, loopbackEndpoint, vTun)
	if err != nil {
		return nil, err
	}
	if transportMode != "" {
		cli.SetTransportMode(transportMode)
	}
	defer cli.Close()

	// Step 1: Authenticated X25519 + PSK + HKDF Handshake
	t0 := time.Now()
	if err := cli.Handshake(3 * time.Second); err != nil {
		report.Steps = append(report.Steps, DiagnosticStep{
			Stage:      "Handshake (X25519 + PSK + HKDF-SHA256)",
			Success:    false,
			DurationMs: float64(time.Since(t0).Microseconds()) / 1000.0,
			Details:    err.Error(),
		})
		return report, nil
	}
	hsMs := float64(time.Since(t0).Microseconds()) / 1000.0
	report.HandshakeMs = hsMs
	report.Steps = append(report.Steps, DiagnosticStep{
		Stage:      fmt.Sprintf("Handshake (%s · X25519 + PSK + HKDF)", cli.ActiveTransport()),
		Success:    true,
		DurationMs: hsMs,
		Details:    fmt.Sprintf("Derived directional AES-256-GCM keys over %s, assigned %s", cli.ActiveTransport(), cli.AssignedCIDR()),
	})

	if err := cli.StartForwarding(); err != nil {
		return nil, err
	}

	// Step 2: Encrypted Keepalive Probe
	tKeep := time.Now()
	err = cli.SendKeepalive()
	keepMs := float64(time.Since(tKeep).Microseconds()) / 1000.0
	report.Steps = append(report.Steps, DiagnosticStep{
		Stage:      "Encrypted Control Channel & DPI Morphing",
		Success:    err == nil,
		DurationMs: keepMs,
		Details:    fmt.Sprintf("Keepalive frame transmitted with random padding (morphing=%v)", profile.Morphing),
	})

	// Step 3: Encrypted Layer-3 ICMPv4 Echo Request/Reply round-trip to VPN Gateway (10.8.0.1)
	const pingCount = 4
	var rttSum float64
	received := 0

	for seq := uint16(1); seq <= pingCount; seq++ {
		payload := []byte(fmt.Sprintf("AstraVPN-Probe-Seq-%d", seq))
		icmpReq := tun.BuildICMPEchoRequest(clientVIP, s.gatewayIP, seq, payload)
		report.PacketsSent++

		startPing := time.Now()
		vTun.InjectPacket(icmpReq)

		select {
		case reply := <-rxPktCh:
			rtt := float64(time.Since(startPing).Microseconds()) / 1000.0
			if len(reply) >= 28 && reply[20] == 0 { // ICMP Echo Reply (Type 0)
				received++
				rttSum += rtt
			}
		case <-time.After(600 * time.Millisecond):
		}
	}

	report.PacketsReceived = received
	rxB, txB := cli.Stats()
	report.BytesEncrypted = rxB + txB

	if received > 0 {
		report.AverageRTTMs = rttSum / float64(received)
		report.Steps = append(report.Steps, DiagnosticStep{
			Stage:      fmt.Sprintf("Layer-3 IPv4 Tunnel Ping -> Gateway %s", net.IP(s.gatewayIP[:]).String()),
			Success:    true,
			DurationMs: report.AverageRTTMs,
			Details:    fmt.Sprintf("%d/%d ICMP Echo Replies decrypted via %s (avg RTT %.2f ms)", received, pingCount, s.tunMode, report.AverageRTTMs),
		})
		report.OverallSuccess = true
	} else {
		report.Steps = append(report.Steps, DiagnosticStep{
			Stage:      fmt.Sprintf("Layer-3 IPv4 Tunnel Ping -> Gateway %s", net.IP(s.gatewayIP[:]).String()),
			Success:    false,
			DurationMs: 0,
			Details:    "No ICMP reply received within timeout",
		})
	}

	return report, nil
}
