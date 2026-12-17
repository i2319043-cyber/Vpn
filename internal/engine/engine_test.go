package engine

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func TestEndToEndTunnelAndPeerIsolation(t *testing.T) {
	tmpDir := t.TempDir()
	st, err := store.Open(filepath.Join(tmpDir, "state.json"), "127.0.0.1:0", "secretpass")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}

	settings := st.GetSettings()
	prefix, _ := netip.ParsePrefix(settings.SubnetCIDR)
	vServerTun := tun.NewVirtualTUN("astra-test0", prefix.Addr().As4(), settings.MTU, true)

	srv, err := NewServer(st, "127.0.0.1:0", vServerTun, "virtual-tun")
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	srv.Start()
	defer srv.Close()

	// Create peer and run full diagnostic E2E tunnel test
	peer, err := st.CreatePeer(store.CreatePeerRequest{
		Name:           "Alice-Android",
		TrafficLimitGB: 10,
		ExpiresInDays:  30,
	})
	if err != nil {
		t.Fatalf("create peer: %v", err)
	}
	if peer.SubscriptionToken == "" {
		t.Fatal("expected generated subscription_token for Android client")
	}

	report, err := srv.RunSelfTest(peer.ID)
	if err != nil {
		t.Fatalf("RunSelfTest error: %v", err)
	}
	if !report.OverallSuccess || report.PacketsReceived != 4 {
		t.Fatalf("expected successful 4-packet self-test, got %+v", report)
	}

	// Test Multi-Server Cluster registration + Node Agent Sync + Client Manifest
	secondaryNode, nodePrivHex, err := st.CreateNode(store.RegisterNodeRequest{
		Name:        "Netherlands #1",
		CountryCode: "NL",
		Region:      "Amsterdam, NL",
		Endpoint:    "127.0.0.1:51822",
	})
	if err != nil || nodePrivHex == "" {
		t.Fatalf("CreateNode error: %v", err)
	}

	manifest, err := st.BuildClientManifest(peer.SubscriptionToken)
	if err != nil {
		t.Fatalf("BuildClientManifest error: %v", err)
	}
	if len(manifest.Nodes) != 2 {
		t.Fatalf("expected 2 nodes in Android manifest, got %d", len(manifest.Nodes))
	}

	// Spin up an actual secondary Data-Plane Node synced via AuthenticateNodeAgent
	_, peersSnap, syncSettings, err := st.AuthenticateNodeAgent(secondaryNode.AgentToken, "", "127.0.0.1:0", 0)
	if err != nil {
		t.Fatalf("AuthenticateNodeAgent failed: %v", err)
	}

	nodeStore, err := store.Open(filepath.Join(tmpDir, "node2.json"), "127.0.0.1:0", "unused")
	if err != nil {
		t.Fatal(err)
	}
	nodeStore.SyncFromPeersSnapshot(peersSnap, syncSettings.SubnetCIDR, syncSettings.MTU)

	vNode2Tun := tun.NewVirtualTUN("astra-node2", prefix.Addr().As4(), syncSettings.MTU, true)
	nodeKP, err := crypto.KeyPairFromPrivateHex(nodePrivHex)
	if err != nil {
		t.Fatal(err)
	}
	node2Srv, err := NewServerWithKeyPair(nodeStore, nodeKP, "127.0.0.1:0", vNode2Tun, "virtual-tun")
	if err != nil {
		t.Fatal(err)
	}
	node2Srv.Start()
	defer node2Srv.Close()

	// Connect client to the secondary Netherlands node using the manifest config
	var nlCfg *store.ClientProfileConfig
	for i := range manifest.Nodes {
		if manifest.Nodes[i].ID == secondaryNode.ID {
			nlCfg = &manifest.Nodes[i].TunnelConfig
			break
		}
	}
	if nlCfg == nil {
		t.Fatal("secondary node missing from manifest")
	}

	_, port2, _ := net.SplitHostPort(node2Srv.UDPAddr())
	addr4, _ := netip.ParseAddr(nlCfg.AssignedIP)
	cliTun := tun.NewVirtualTUN("cli-nl", addr4.As4(), nlCfg.MTU, false)
	cli, err := NewClient(nlCfg, net.JoinHostPort("127.0.0.1", port2), cliTun)
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()

	if err := cli.Handshake(2 * time.Second); err != nil {
		t.Fatalf("handshake against secondary cluster node failed: %v", err)
	}
}

func TestDualTransportTLSFallbackAndSQLiteBilling(t *testing.T) {
	tmpDir := t.TempDir()
	dbPath := filepath.Join(tmpDir, "astravpn.db")

	st, err := store.Open(dbPath, "127.0.0.1:0", "adminpass")
	if err != nil {
		t.Fatalf("open sqlite store: %v", err)
	}
	defer st.Close()

	if st.StorageEngine() != "sqlite-wal" {
		t.Fatalf("expected sqlite-wal storage engine, got %q", st.StorageEngine())
	}

	// 1. Test Variant 1: Telegram 3-day trial + Paid Order + Webhook Auto-Renewal
	trialPeer, _, err := st.ActivateTelegramTrial(99887766, "ivan_vpn", "Ivan")
	if err != nil {
		t.Fatalf("ActivateTelegramTrial failed: %v", err)
	}
	if !trialPeer.TrialUsed || trialPeer.SubscriptionToken == "" {
		t.Fatalf("unexpected trial peer state: %+v", trialPeer)
	}
	// Duplicate trial for same Telegram ID must be rejected
	if _, _, err := st.ActivateTelegramTrial(99887766, "ivan_vpn", "Ivan"); err == nil {
		t.Fatal("expected duplicate trial to be rejected")
	}

	ord, err := st.CreatePaymentOrder(99887766, "ivan_vpn", "Ivan", "pro_30d", "yookassa")
	if err != nil {
		t.Fatalf("CreatePaymentOrder failed: %v", err)
	}
	renewedPeer, paidOrd, err := st.CompletePaymentOrder(ord.ID)
	if err != nil || paidOrd.Status != "paid" {
		t.Fatalf("CompletePaymentOrder failed: %v", err)
	}
	// 3 days trial + 30 days paid = ~33 days remaining
	if renewedPeer.ExpiresAt == nil || time.Until(*renewedPeer.ExpiresAt) < 32*24*time.Hour {
		t.Fatalf("expected stacked expiration > 32 days, got %v", renewedPeer.ExpiresAt)
	}

	// 2. Test Variant 3: TCP/TLS 1.3 Fallback transport + Auto-Fallback when UDP is blocked
	settings := st.GetSettings()
	prefix, _ := netip.ParsePrefix(settings.SubnetCIDR)
	vServerTun := tun.NewVirtualTUN("astra-tls0", prefix.Addr().As4(), settings.MTU, true)

	srv, err := NewServer(st, "127.0.0.1:0", vServerTun, "virtual-tun")
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	if err := srv.EnableTLSFallback("127.0.0.1:0"); err != nil {
		t.Fatalf("EnableTLSFallback: %v", err)
	}
	srv.Start()
	defer srv.Close()

	// Run full E2E ICMP self-test explicitly over TCP/TLS 1.3
	tlsReport, err := srv.RunSelfTestWithTransport(renewedPeer.ID, "tls")
	if err != nil {
		t.Fatalf("RunSelfTestWithTransport(tls) failed: %v", err)
	}
	if !tlsReport.OverallSuccess || tlsReport.PacketsReceived != 4 {
		t.Fatalf("expected 4/4 ICMP packets over TLS 1.3 tunnel, got %+v", tlsReport)
	}

	// Simulate ISP blocking UDP completely (point UDP to closed port 127.0.0.1:9) while TLS endpoint is reachable
	cfg, err := st.ExportClientProfile(renewedPeer.ID)
	if err != nil {
		t.Fatal(err)
	}
	_, tlsPort, _ := net.SplitHostPort(srv.TLSAddr())
	cfg.ServerEndpoint = "127.0.0.1:9" // Unreachable/blackholed UDP port
	cfg.TLSEndpoint = net.JoinHostPort("127.0.0.1", tlsPort)

	vip, _ := netip.ParseAddr(cfg.AssignedIP)
	vCliTun := tun.NewVirtualTUN("cli-autofallback", vip.As4(), cfg.MTU, false)
	cli, err := NewClient(cfg, "", vCliTun)
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	cli.SetTransportMode("auto")

	if err := cli.Handshake(4 * time.Second); err != nil {
		t.Fatalf("Auto-fallback UDP -> TLS 1.3 handshake failed: %v", err)
	}
	if cli.ActiveTransport() != "tls" {
		t.Fatalf("expected client to auto-fallback to 'tls', got %q", cli.ActiveTransport())
	}

	// 3. Test Device Limit enforcement (max 3 devices per subscription + reset)
	for i := 1; i <= 3; i++ {
		if err := st.RegisterOrVerifyDevice(renewedPeer.SubscriptionToken, "dev_"+string(rune('0'+i)), "Phone", "android", "2.2.0"); err != nil {
			t.Fatalf("device %d registration should succeed: %v", i, err)
		}
	}
	// Re-verifying an already registered device must succeed
	if err := st.RegisterOrVerifyDevice(renewedPeer.SubscriptionToken, "dev_1", "Phone 1", "android", "2.2.0"); err != nil {
		t.Fatalf("existing device re-verify failed: %v", err)
	}
	// 4th distinct device must be blocked
	if err := st.RegisterOrVerifyDevice(renewedPeer.SubscriptionToken, "dev_4", "Intruder Phone", "android", "2.2.0"); err == nil {
		t.Fatal("expected 4th device to be rejected by Device Limit")
	}
	// Resetting devices allows binding a fresh smartphone
	if _, err := st.ResetPeerDevices(renewedPeer.SubscriptionToken, ""); err != nil {
		t.Fatalf("ResetPeerDevices failed: %v", err)
	}
	if err := st.RegisterOrVerifyDevice(renewedPeer.SubscriptionToken, "dev_4", "New Phone", "android", "2.2.0"); err != nil {
		t.Fatalf("expected device 4 to succeed after reset: %v", err)
	}

	// 4. Test RFC 6455 Binary WebSocket (`ws://`) Upgrade Tunneling end-to-end
	wsLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer wsLn.Close()
	go func() {
		conn, err := wsLn.Accept()
		if err != nil {
			return
		}
		buf := make([]byte, 1024)
		_, _ = conn.Read(buf)
		_, _ = conn.Write([]byte("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"))
		srv.ServeHijackedStream(conn)
	}()

	cfgWS, _ := st.ExportClientProfile(renewedPeer.ID)
	cfgWS.ServerEndpoint = "127.0.0.1:9"
	cfgWS.TLSEndpoint = "ws://" + wsLn.Addr().String() + "/api/tunnel/ws"
	addrWS, _ := netip.ParseAddr(cfgWS.AssignedIP)
	wsCliTun := tun.NewVirtualTUN("cli-ws0", addrWS.As4(), cfgWS.MTU, false)
	gotReply := make(chan []byte, 1)
	wsCliTun.SetPacketSink(func(pkt []byte) {
		select {
		case gotReply <- pkt:
		default:
		}
	})
	wsCli, err := NewClient(cfgWS, "", wsCliTun)
	if err != nil {
		t.Fatal(err)
	}
	defer wsCli.Close()
	if err := wsCli.Handshake(3 * time.Second); err != nil {
		t.Fatalf("RFC 6455 WebSocket tunnel handshake failed: %v", err)
	}
	if err := wsCli.StartForwarding(); err != nil {
		t.Fatal(err)
	}
	echoPayload := tun.BuildICMPEchoRequest(addrWS.As4(), prefix.Addr().As4(), 1, []byte("WS-TUNNEL-OK"))
	wsCliTun.InjectPacket(echoPayload)
	select {
	case replyPkt := <-gotReply:
		if len(replyPkt) < 28 {
			t.Fatalf("short ICMP reply over WebSocket: %d", len(replyPkt))
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for ICMP echo reply over RFC 6455 WebSocket tunnel")
	}
}

// TestKeepaliveWatchdogMarksTunnelDead guards the Android "ЗАЩИЩЕНО over a dead tunnel" bug:
// when the server stops answering keepalives, the client must latch IsDead() instead of
// forwarding nothing forever behind a green shield.
func TestKeepaliveWatchdogMarksTunnelDead(t *testing.T) {
	cfg := store.ClientProfileConfig{
		Version:         1,
		ServerEndpoint:  "127.0.0.1:9", // nothing listens: reads fail, no pong ever arrives
		ServerPublicKey: strings.Repeat("00", 32),
		ClientPrivKey:   strings.Repeat("11", 32),
		PresharedKey:    strings.Repeat("22", 32),
		AssignedIP:      "10.8.0.2",
		SubnetPrefix:    24,
		MTU:             1380,
	}
	cli, err := NewClient(&cfg, "", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()

	if cli.IsDead() {
		t.Fatal("fresh client must not be dead")
	}

	// Simulate a pong that has gone stale well past the watchdog budget.
	cli.deadAfter = 10 * time.Millisecond
	cli.lastPongNs.Store(time.Now().Add(-time.Hour).UnixNano())

	cli.wg.Add(1)
	go cli.keepaliveLoop()

	select {
	case <-cli.DeadCh():
	case <-time.After(25 * time.Second):
		t.Fatal("watchdog did not mark the tunnel dead after keepalive silence")
	}
	if !cli.IsDead() {
		t.Fatal("IsDead() must report true after the watchdog fired")
	}
	if got := cli.DeadReason(); got != "watchdog_silence" {
		t.Fatalf("DeadReason() = %q, want watchdog_silence", got)
	}
}

// TestTLSReadLoopFailureMarksTunnelDead ensures a broken framed stream is reported instead of
// silently returning (the behaviour that left the UI stuck on "ЗАЩИЩЕНО").
func TestTLSReadLoopFailureMarksTunnelDead(t *testing.T) {
	cli := &Client{
		deadCh:    make(chan struct{}),
		deadAfter: time.Minute,
		stopCh:    make(chan struct{}),
	}
	local, remote := net.Pipe()
	_ = remote.Close() // immediately broken stream
	cli.tlsStream = &tlsFrameConn{conn: local}
	cli.wg.Add(1)
	go cli.tlsReadLoop()

	select {
	case <-cli.DeadCh():
	case <-time.After(5 * time.Second):
		t.Fatal("tlsReadLoop did not report a dead tunnel on a broken stream")
	}
	if got := cli.DeadReason(); got != "transport_read_error" {
		t.Fatalf("DeadReason() = %q, want transport_read_error", got)
	}
}

// A real deployment must NOT probe port 443: it belongs to Caddy (admin panel), so a probe
// would only add dead waiting time to the UDP fallback.
func TestTLSCandidatesSkips443OnRealHost(t *testing.T) {
	cli := &Client{cfg: &store.ClientProfileConfig{TLSEndpoint: "vpn.example.com:8443"}}
	if got := cli.tlsCandidates(); len(got) != 1 || got[0] != "vpn.example.com:8443" {
		t.Fatalf("candidates = %v, want only the configured 8443 entry", got)
	}
	// Same for a bare IP — that address points at vpn-server, never at the TLS proxy.
	cliIP := &Client{cfg: &store.ClientProfileConfig{TLSEndpoint: "85.192.26.199:8443"}}
	if got := cliIP.tlsCandidates(); len(got) != 1 {
		t.Fatalf("candidates = %v, want no 443 probe for a bare IP", got)
	}
}

// The loopback demo stand is fronted by Caddy, so there 443 is a legitimate second candidate.
func TestTLSCandidatesAdds443ForLoopback(t *testing.T) {
	cli := &Client{cfg: &store.ClientProfileConfig{TLSEndpoint: "127.0.0.1:8443"}}
	got := cli.tlsCandidates()
	want := []string{"127.0.0.1:8443", "127.0.0.1:443"}
	if len(got) != len(want) {
		t.Fatalf("candidates = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("candidates[%d] = %q, want %q", i, got[i], want[i])
		}
	}
}

// A profile already on 443 must not produce a duplicate candidate.
func TestTLSCandidatesNoDuplicateOn443(t *testing.T) {
	cli := &Client{cfg: &store.ClientProfileConfig{TLSEndpoint: "vpn.example.com:443"}}
	if got := cli.tlsCandidates(); len(got) != 1 || got[0] != "vpn.example.com:443" {
		t.Fatalf("candidates = %v, want single 443 entry", got)
	}
}

// WebSocket tunnels (demo stand) have exactly one address and must never be rewritten.
func TestTLSCandidatesKeepsWSS(t *testing.T) {
	cli := &Client{cfg: &store.ClientProfileConfig{TLSEndpoint: "wss://demo.example.com/api/tunnel/ws"}}
	got := cli.tlsCandidates()
	if len(got) != 1 || got[0] != "wss://demo.example.com/api/tunnel/ws" {
		t.Fatalf("candidates = %v, want the original wss entry", got)
	}
}

func TestPinggyNoSplashHeader(t *testing.T) {
	for _, tc := range []struct {
		host string
		want string
	}{
		{"ziusx-104-40-47-152.run.pinggy-free.link", "X-Pinggy-No-Splash: true\r\n"},
		{"PINGGY-FREE.LINK", "X-Pinggy-No-Splash: true\r\n"},
		{"lovtx-135-232-208-178.free.pinggy.net", "X-Pinggy-No-Splash: true\r\n"},
		{"free.pinggy.net", "X-Pinggy-No-Splash: true\r\n"},
		{"demo.example.com", ""},
		{"notpinggy-free.link.example.com", ""},
		{"notfree.pinggy.net.example.com", ""},
	} {
		if got := pinggyNoSplashHeader(tc.host); got != tc.want {
			t.Errorf("pinggyNoSplashHeader(%q) = %q, want %q", tc.host, got, tc.want)
		}
	}
}

func TestWSFallbackCandidatesTryCompatibilityPathAfterSecretPath(t *testing.T) {
	secret := "wss://demo.example.com/ws/secret-token"
	got := wsFallbackCandidates(secret, secret)
	want := []string{"wss://demo.example.com/api/tunnel/ws"}
	if len(got) != len(want) {
		t.Fatalf("fallbacks = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("fallbacks[%d] = %q, want %q", i, got[i], want[i])
		}
	}
}

func TestWSFallbackCandidatesDoesNotRewriteArbitraryPaths(t *testing.T) {
	for _, endpoint := range []string{
		"wss://demo.example.com/custom/secret",
		"wss://demo.example.com/api/tunnel/ws",
		"demo.example.com:8443",
	} {
		if got := wsFallbackCandidates(endpoint, ""); len(got) != 0 {
			t.Errorf("fallbacks for %q = %v, want none", endpoint, got)
		}
	}
}

// TestTLSPeerIdentity: SNI and chain verification must follow the endpoint shape. A real DNS
// name gets a verified handshake (so it looks exactly like browser HTTPS); a bare IP gets no
// name and no verification, because there is no chain to check.
func TestTLSPeerIdentity(t *testing.T) {
	cases := []struct {
		ep         string
		wantSNI    string
		wantVerify bool
	}{
		{"tls://astravpn79.duckdns.org:8443", "astravpn79.duckdns.org", true},
		{"astravpn79.duckdns.org:8443", "astravpn79.duckdns.org", true},
		{"wss://astravpn79.duckdns.org/ws/abc", "astravpn79.duckdns.org", true},
		{"tls://85.192.26.199:8443", "85.192.26.199", false},
		{"85.192.26.199:8443", "85.192.26.199", false},
		{"tls://[::1]:8443", "::1", false},
		{"", "", false},
	}
	for _, c := range cases {
		sni, verify := tlsPeerIdentity(c.ep)
		if sni != c.wantSNI || verify != c.wantVerify {
			t.Errorf("tlsPeerIdentity(%q) = (%q,%v), want (%q,%v)", c.ep, sni, verify, c.wantSNI, c.wantVerify)
		}
	}
}

func TestWSSDialAUsesLegacyHostnameResolution(t *testing.T) {
	resolverCalled := false
	cli := &Client{resolveHost: func(string) string {
		resolverCalled = true
		return "192.0.2.17"
	}}
	target, err := cli.dialTargetForEndpoint("wss://mirror.example.test/ws/private", time.Second)
	if err != nil {
		t.Fatalf("get WSS dial target: %v", err)
	}
	if resolverCalled {
		t.Fatal("legacy WSS A/B path unexpectedly used the native resolver")
	}
	if target != "mirror.example.test:443" {
		t.Fatalf("WSS dial target = %q, want hostname mirror.example.test:443", target)
	}
}

func TestDirectTLSDialStillUsesNativeResolver(t *testing.T) {
	var resolvedHost string
	cli := &Client{resolveHost: func(host string) string {
		resolvedHost = host
		return "192.0.2.18"
	}}
	target, err := cli.dialTargetForEndpoint("vpn.example.test:8443", time.Second)
	if err != nil {
		t.Fatalf("resolve direct TLS dial target: %v", err)
	}
	if resolvedHost != "vpn.example.test" {
		t.Fatalf("native resolver received host %q, want vpn.example.test", resolvedHost)
	}
	if target != "192.0.2.18:8443" {
		t.Fatalf("TLS dial target = %q, want 192.0.2.18:8443", target)
	}
}

func TestPerformWSUpgradeReportsStatusReadError(t *testing.T) {
	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()

	serverDone := make(chan struct{})
	go func() {
		defer close(serverDone)
		defer serverConn.Close()
		reader := bufio.NewReader(serverConn)
		for {
			line, err := reader.ReadString('\n')
			if err != nil || line == "\r\n" {
				return
			}
		}
	}()

	_, err := performWSUpgrade(clientConn, "ws://mirror.example.test/ws/private", time.Second)
	<-serverDone
	if err == nil || !strings.Contains(err.Error(), "read WSS upgrade response: EOF") {
		t.Fatalf("upgrade error = %v, want underlying EOF to be preserved", err)
	}
}

// TestLadderBudgets: the auto transport must escalate fast (1.5s / 6s / 10s) and the mobile
// layer must give one pass enough room to reach the last rung.
func TestLadderBudgets(t *testing.T) {
	if ladderUDPTimeout != 1500*time.Millisecond {
		t.Fatalf("UDP probe = %v, want 1.5s", ladderUDPTimeout)
	}
	if ladderTLSTimeout != 6*time.Second {
		t.Fatalf("TLS rung = %v, want 6s", ladderTLSTimeout)
	}
	if ladderWSTimeout != 10*time.Second {
		t.Fatalf("WS rung = %v, want 10s", ladderWSTimeout)
	}
	if total := ladderUDPTimeout + ladderTLSTimeout + ladderWSTimeout; total > 20*time.Second {
		t.Fatalf("worst-case ladder %v is too slow for a phone", total)
	}
}

// TestWSEndpointFallbackReachesLastRung: with UDP and TLS both dead, the client must try the
// stealth WebSocket endpoint and report it in the error chain instead of giving up silently.
func TestWSEndpointFallbackReachesLastRung(t *testing.T) {
	tmpDir := t.TempDir()
	st, err := store.Open(filepath.Join(tmpDir, "state.json"), "127.0.0.1:0", "secretpass")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()
	peer, _, err := st.ActivateTelegramTrial(777001, "ws_user", "WS")
	if err != nil {
		t.Fatalf("create peer: %v", err)
	}
	cfg, err := st.ExportClientProfile(peer.ID)
	if err != nil {
		t.Fatalf("export profile: %v", err)
	}
	// Point every rung at a closed port so the ladder burns through and fails fast.
	cfg.ServerEndpoint = "127.0.0.1:1"
	cfg.TLSEndpoint = "127.0.0.1:1"
	vip, _ := netip.ParseAddr(cfg.AssignedIP)
	vCliTun := tun.NewVirtualTUN("cli-wsfallback", vip.As4(), cfg.MTU, false)
	cli, err := NewClient(cfg, "", vCliTun)
	if err != nil {
		t.Fatalf("client: %v", err)
	}
	defer cli.Close()
	cli.SetWSEndpoint("wss://127.0.0.1:1/ws/deadbeef")
	cli.SetTransportMode("auto")
	start := time.Now()
	if err := cli.Handshake(8 * time.Second); err == nil {
		t.Fatal("handshake unexpectedly succeeded against a closed port")
	} else if !strings.Contains(err.Error(), "websocket") {
		t.Fatalf("error chain does not mention the websocket rung: %v", err)
	}
	if elapsed := time.Since(start); elapsed > 20*time.Second {
		t.Fatalf("dead ladder took %v, want < 20s", elapsed)
	}
}

// TestReloadTLSCertificateKeepsListener: a renewal must swap the served certificate in place.
// The point is not cosmetic — restarting the service instead drops every tunnel, including the
// SSH session of an operator who works on the server through its own VPN.
func TestReloadTLSCertificateKeepsListener(t *testing.T) {
	dir := t.TempDir()
	certA, keyA := writeSelfSigned(t, dir, "alpha.example")
	certB, keyB := writeSelfSigned(t, dir, "beta.example")
	live := filepath.Join(dir, "live.pem")
	liveKey := filepath.Join(dir, "live.key")
	copyFile(t, certA, live)
	copyFile(t, keyA, liveKey)

	st, err := store.Open(filepath.Join(dir, "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()
	srv, err := NewServer(st, "127.0.0.1:0", tun.NewVirtualTUN("reload-tun", [4]byte{10, 8, 0, 1}, 1400, true), "virtual-tun")
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	defer srv.Close()
	if err := srv.EnableTLSFallbackWithCert("127.0.0.1:0", live, liveKey); err != nil {
		t.Fatalf("enable tls: %v", err)
	}
	addr := srv.TLSAddr()
	before := readPeerCertCN(t, addr, "alpha.example")
	if before != "alpha.example" {
		t.Fatalf("before reload served %q, want alpha.example", before)
	}

	// Simulate a renewal: the files on disk change, the process keeps running.
	copyFile(t, certB, live)
	copyFile(t, keyB, liveKey)
	if err := srv.ReloadTLSCertificate(); err != nil {
		t.Fatalf("reload: %v", err)
	}
	after := readPeerCertCN(t, addr, "beta.example")
	if after != "beta.example" {
		t.Fatalf("after reload served %q, want beta.example — the listener did not pick up the new cert", after)
	}
	if info := srv.TLSCertificateInfo(); !strings.Contains(info, "beta.example") {
		t.Fatalf("TLSCertificateInfo() = %q, want it to mention beta.example", info)
	}
}

func writeSelfSigned(t *testing.T, dir, cn string) (certPath, keyPath string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()),
		Subject:      pkix.Name{CommonName: cn},
		DNSNames:     []string{cn},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("cert: %v", err)
	}
	certPath = filepath.Join(dir, cn+".crt")
	keyPath = filepath.Join(dir, cn+".key")
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, _ := x509.MarshalECPrivateKey(key)
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	if err := os.WriteFile(certPath, certPEM, 0o600); err != nil {
		t.Fatalf("write cert: %v", err)
	}
	if err := os.WriteFile(keyPath, keyPEM, 0o600); err != nil {
		t.Fatalf("write key: %v", err)
	}
	return certPath, keyPath
}

func copyFile(t *testing.T, from, to string) {
	t.Helper()
	data, err := os.ReadFile(from)
	if err != nil {
		t.Fatalf("read %s: %v", from, err)
	}
	if err := os.WriteFile(to, data, 0o600); err != nil {
		t.Fatalf("write %s: %v", to, err)
	}
}

func readPeerCertCN(t *testing.T, addr, serverName string) string {
	t.Helper()
	d := &net.Dialer{Timeout: 3 * time.Second}
	conn, err := tls.DialWithDialer(d, "tcp", addr, &tls.Config{InsecureSkipVerify: true, ServerName: serverName})
	if err != nil {
		t.Fatalf("tls dial %s: %v", addr, err)
	}
	defer conn.Close()
	certs := conn.ConnectionState().PeerCertificates
	if len(certs) == 0 {
		t.Fatal("no peer certificate")
	}
	return certs[0].Subject.CommonName
}
