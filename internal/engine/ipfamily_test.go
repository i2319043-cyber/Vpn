package engine

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/netip"
	"path/filepath"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func resetFamilyMemory(t *testing.T) {
	t.Helper()
	ipv6PreferredUntil.Store(0)
	t.Cleanup(func() { ipv6PreferredUntil.Store(0) })
}

func TestFamilyOrderAndMemory(t *testing.T) {
	resetFamilyMemory(t)
	now := time.Now()
	if got := familyOrder(now); got[0] != familyDefault || got[1] != familyIPv6 {
		t.Fatalf("default order = %v, want [default ipv6]", got)
	}
	rememberFamilySuccess(familyIPv6, now)
	if got := familyOrder(now.Add(time.Minute)); got[0] != familyIPv6 || got[1] != familyDefault {
		t.Fatalf("order after IPv6 success = %v, want [ipv6 default]", got)
	}
	if got := familyOrder(now.Add(ipv6PreferenceTTL + time.Second)); got[0] != familyDefault {
		t.Fatalf("order after TTL = %v, want default first again", got)
	}
	rememberFamilySuccess(familyDefault, now)
	if got := familyOrder(now.Add(time.Second)); got[0] != familyDefault {
		t.Fatalf("order after default success = %v, want default first", got)
	}
}

func TestEndpointIsIPLiteral(t *testing.T) {
	cases := map[string]bool{
		"203.0.113.5:51820":         true,
		"[2001:db8::1]:51820":       true,
		"vpn.example.test:51820":    false,
		"not-a-host-port":           false,
		"[2001:db8::1]:8443":        true,
		"astravpn79.duckdns.org:80": false,
	}
	for ep, want := range cases {
		if got := endpointIsIPLiteral(ep); got != want {
			t.Errorf("endpointIsIPLiteral(%q) = %v, want %v", ep, got, want)
		}
	}
}

func TestResolveIPv6HostPort(t *testing.T) {
	orig := lookupIPv6Func
	t.Cleanup(func() { lookupIPv6Func = orig })
	lookups := 0
	lookupIPv6Func = func(_ context.Context, host string, _ func(int) error) ([]net.IP, error) {
		lookups++
		if host == "v6.example.test" {
			return []net.IP{net.ParseIP("2001:db8::7")}, nil
		}
		return nil, errors.New("NXDOMAIN")
	}

	got, err := resolveIPv6HostPort("[2001:db8::1]:51820", nil, nil, time.Second)
	if err != nil || got != "[2001:db8::1]:51820" {
		t.Fatalf("IPv6 literal: got %q, %v", got, err)
	}
	if _, err := resolveIPv6HostPort("203.0.113.5:51820", nil, nil, time.Second); !errors.Is(err, errNoIPv6) {
		t.Fatalf("IPv4 literal must report errNoIPv6, got %v", err)
	}
	if lookups != 0 {
		t.Fatalf("literals must not trigger DNS lookups, got %d", lookups)
	}

	native := func(string) string { return "2001:db8::55" }
	got, err = resolveIPv6HostPort("v6.example.test:8443", native, nil, time.Second)
	if err != nil || got != "[2001:db8::55]:8443" || lookups != 0 {
		t.Fatalf("native IPv6 answer: got %q, %v (lookups=%d)", got, err, lookups)
	}

	nativeV4 := func(string) string { return "192.0.2.9" }
	got, err = resolveIPv6HostPort("v6.example.test:8443", nativeV4, nil, time.Second)
	if err != nil || got != "[2001:db8::7]:8443" || lookups != 1 {
		t.Fatalf("native IPv4 answer must fall through to AAAA lookup: got %q, %v (lookups=%d)", got, err, lookups)
	}

	if _, err := resolveIPv6HostPort("nov6.example.test:8443", nil, nil, time.Second); !errors.Is(err, errNoIPv6) {
		t.Fatalf("host without AAAA must report errNoIPv6, got %v", err)
	}
}

func TestDialTargetForEndpointFamily(t *testing.T) {
	cli := &Client{
		resolveHost: func(string) string { return "192.0.2.18" },
		resolveIPv6: func(hostPort string, _ time.Duration) (string, error) {
			if hostPort != "vpn.example.test:8443" {
				t.Fatalf("IPv6 resolver got %q, want vpn.example.test:8443", hostPort)
			}
			return "[2001:db8::18]:8443", nil
		},
	}
	got, err := cli.dialTargetForEndpointFamily("vpn.example.test:8443", time.Second, familyDefault)
	if err != nil || got != "192.0.2.18:8443" {
		t.Fatalf("default family target = %q, %v; want 192.0.2.18:8443", got, err)
	}
	got, err = cli.dialTargetForEndpointFamily("vpn.example.test:8443", time.Second, familyIPv6)
	if err != nil || got != "[2001:db8::18]:8443" {
		t.Fatalf("IPv6 family target = %q, %v; want [2001:db8::18]:8443", got, err)
	}

	cli.resolveIPv6 = func(string, time.Duration) (string, error) { return "", errNoIPv6 }
	if _, err := cli.dialTargetForEndpointFamily("vpn.example.test:8443", time.Second, familyIPv6); !errors.Is(err, errSkipFamily) {
		t.Fatalf("missing AAAA must be a skip, got %v", err)
	}
}

// familyTestEnv starts a real server on 127.0.0.1 and returns its UDP port, a closed
// (dead) UDP port and a client profile. IPv6 is simulated by a resolver hook that returns the
// live loopback address, so the fallback logic is exercised without needing IPv6 networking.
func familyTestEnv(t *testing.T) (livePort, deadPort string, cfg *store.ClientProfileConfig, newTun func() tun.Device) {
	t.Helper()
	tmpDir := t.TempDir()
	st, err := store.Open(filepath.Join(tmpDir, "state.json"), "127.0.0.1:0", "secretpass")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	settings := st.GetSettings()
	prefix, _ := netip.ParsePrefix(settings.SubnetCIDR)
	srvTun := tun.NewVirtualTUN("astra-fam0", prefix.Addr().As4(), settings.MTU, true)
	srv, err := NewServer(st, "127.0.0.1:0", srvTun, "virtual-tun")
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	srv.Start()
	t.Cleanup(func() { _ = srv.Close() })

	peer, err := st.CreatePeer(store.CreatePeerRequest{Name: "family-test", TrafficLimitGB: 1, ExpiresInDays: 1})
	if err != nil {
		t.Fatalf("create peer: %v", err)
	}
	manifest, err := st.BuildClientManifest(peer.SubscriptionToken)
	if err != nil || len(manifest.Nodes) == 0 {
		t.Fatalf("manifest: %v (nodes=%d)", err, len(manifest.Nodes))
	}
	cfg = &manifest.Nodes[0].TunnelConfig

	_, livePort, _ = net.SplitHostPort(srv.UDPAddr())

	dead, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("reserve dead port: %v", err)
	}
	_, deadPort, _ = net.SplitHostPort(dead.LocalAddr().String())
	_ = dead.Close()

	addr4, _ := netip.ParseAddr(cfg.AssignedIP)
	newTun = func() tun.Device {
		return tun.NewVirtualTUN("cli-fam", addr4.As4(), cfg.MTU, false)
	}
	return livePort, deadPort, cfg, newTun
}

func TestHandshakeFallsBackToIPv6WhenDefaultAddressIsDead(t *testing.T) {
	resetFamilyMemory(t)
	livePort, deadPort, cfg, newTun := familyTestEnv(t)

	cli, err := NewClient(cfg, "vpn.example.test:"+deadPort, newTun())
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	nativeCalls := 0
	cli.SetHostResolver(func(string) string { nativeCalls++; return "127.0.0.1" })
	cli.resolveIPv6 = func(hostPort string, _ time.Duration) (string, error) {
		if hostPort != "vpn.example.test:"+deadPort {
			t.Fatalf("IPv6 resolver got %q", hostPort)
		}
		return net.JoinHostPort("127.0.0.1", livePort), nil
	}

	start := time.Now()
	if err := cli.Handshake(1500 * time.Millisecond); err != nil {
		t.Fatalf("handshake must succeed through the IPv6 fallback: %v", err)
	}
	if cli.ActiveTransport() != "udp" {
		t.Fatalf("transport = %q, want udp", cli.ActiveTransport())
	}
	if nativeCalls == 0 {
		t.Fatal("the default (IPv4-preferred) address must be tried first")
	}
	if time.Since(start) < 1400*time.Millisecond {
		t.Fatalf("fallback happened after %v; default attempt should have used its full budget first", time.Since(start))
	}
	if time.Now().UnixNano() >= ipv6PreferredUntil.Load() {
		t.Fatal("a successful IPv6 fallback must be remembered")
	}
}

func TestHandshakeUsesDefaultAddressWithoutTouchingIPv6(t *testing.T) {
	resetFamilyMemory(t)
	livePort, _, cfg, newTun := familyTestEnv(t)

	cli, err := NewClient(cfg, "vpn.example.test:"+livePort, newTun())
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	cli.SetHostResolver(func(string) string { return "127.0.0.1" })
	cli.resolveIPv6 = func(string, time.Duration) (string, error) {
		t.Fatal("IPv6 must not be resolved while the default address works")
		return "", nil
	}
	if err := cli.Handshake(2 * time.Second); err != nil {
		t.Fatalf("handshake over the default address failed: %v", err)
	}
	if cli.ActiveFamily() != "ipv4" {
		t.Fatalf("active family = %q, want ipv4", cli.ActiveFamily())
	}
	if ipv6PreferredUntil.Load() != 0 {
		t.Fatal("IPv6 preference must stay cleared when the default address works")
	}
}

func TestHandshakeTriesRememberedIPv6First(t *testing.T) {
	resetFamilyMemory(t)
	livePort, deadPort, cfg, newTun := familyTestEnv(t)
	rememberFamilySuccess(familyIPv6, time.Now())

	cli, err := NewClient(cfg, "vpn.example.test:"+deadPort, newTun())
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	cli.SetHostResolver(func(string) string {
		t.Fatal("the dead default address must not be tried first while IPv6 is remembered")
		return ""
	})
	cli.resolveIPv6 = func(string, time.Duration) (string, error) {
		return net.JoinHostPort("127.0.0.1", livePort), nil
	}
	start := time.Now()
	if err := cli.Handshake(1500 * time.Millisecond); err != nil {
		t.Fatalf("handshake over remembered IPv6 failed: %v", err)
	}
	if time.Since(start) > time.Second {
		t.Fatalf("remembered IPv6 should connect immediately, took %v", time.Since(start))
	}
}

func TestHandshakeIPLiteralDoesNotRetryOtherFamily(t *testing.T) {
	resetFamilyMemory(t)
	_, deadPort, cfg, newTun := familyTestEnv(t)

	cli, err := NewClient(cfg, "127.0.0.1:"+deadPort, newTun())
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	cli.resolveIPv6 = func(string, time.Duration) (string, error) {
		t.Fatal("an IP literal has a single family; IPv6 must not be resolved")
		return "", nil
	}
	if err := cli.Handshake(600 * time.Millisecond); err == nil {
		t.Fatal("handshake to a dead literal address must fail")
	}
}

func TestHandshakeSkipsFamilyWithoutAAAA(t *testing.T) {
	resetFamilyMemory(t)
	_, deadPort, cfg, newTun := familyTestEnv(t)

	cli, err := NewClient(cfg, "vpn.example.test:"+deadPort, newTun())
	if err != nil {
		t.Fatal(err)
	}
	defer cli.Close()
	cli.SetHostResolver(func(string) string { return "127.0.0.1" })
	cli.resolveIPv6 = func(string, time.Duration) (string, error) { return "", errNoIPv6 }
	err = cli.Handshake(600 * time.Millisecond)
	if err == nil {
		t.Fatal("handshake to a dead address without AAAA must fail")
	}
	if errors.Is(err, errSkipFamily) {
		t.Fatalf("a skipped family must not leak into the final error: %v", err)
	}
	if ipv6PreferredUntil.Load() != 0 {
		t.Fatal("a failed fallback must not set the IPv6 preference")
	}
}

func TestIPv4WildcardFallback(t *testing.T) {
	cases := map[string]string{
		"[::]:51820": "0.0.0.0:51820",
		"[::]:8443":  "0.0.0.0:8443",
	}
	for in, want := range cases {
		got, ok := ipv4WildcardFallback(in)
		if !ok || got != want {
			t.Errorf("ipv4WildcardFallback(%q) = %q, %v; want %q", in, got, ok, want)
		}
	}
	for _, in := range []string{"0.0.0.0:51820", "127.0.0.1:0", "[2001:db8::1]:51820", "bad"} {
		if got, ok := ipv4WildcardFallback(in); ok {
			t.Errorf("ipv4WildcardFallback(%q) = %q, must not rewrite non-wildcard addresses", in, got)
		}
	}
}

// Listening on the IPv6 wildcard must work on every host: dual-stack where IPv6 exists and a
// transparent IPv4 fallback where it does not (this sandbox has no IPv6 at all).
func TestListenOnIPv6WildcardWorksEverywhere(t *testing.T) {
	conn, err := listenUDPAddr("[::]:0")
	if err != nil {
		t.Fatalf("UDP listen on [::]: %v", err)
	}
	defer conn.Close()

	// A plain IPv4 client must still reach the socket.
	_, port, _ := net.SplitHostPort(conn.LocalAddr().String())
	c, err := net.Dial("udp", net.JoinHostPort("127.0.0.1", port))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, err := c.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(time.Second))
	buf := make([]byte, 16)
	n, _, err := conn.ReadFromUDP(buf)
	if err != nil || string(buf[:n]) != "ping" {
		t.Fatalf("IPv4 client did not reach the [::] socket: %v", err)
	}

	certPath, keyPath := writeSelfSigned(t, t.TempDir(), "listen.example.test")
	cert, err := tls.LoadX509KeyPair(certPath, keyPath)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := listenTLSAddr("[::]:0", &tls.Config{Certificates: []tls.Certificate{cert}})
	if err != nil {
		t.Fatalf("TLS listen on [::]: %v", err)
	}
	_ = ln.Close()
}
