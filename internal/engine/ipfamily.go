package engine

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/protocol"
)

// IPv4 -> IPv6 automatic fallback.
//
// Problem this solves: on some mobile networks the IPv4 path silently breaks after a radio
// re-attach (NAT64/464XLAT or a dead IPv4 bearer) while IPv6 keeps working. Browsers survive
// because they use IPv6, but every packet to the server's IPv4 address is lost, so the tunnel
// never comes up and even the TLS fallback fails (it also dials the same IPv4 address).
//
// The client therefore tries the existing (IPv4-preferred) address first and, only if that
// fails, repeats the same transport over IPv6. The family that worked is remembered for a
// while so reconnects after a network change do not pay the failed attempt again.

// ipFamily selects which address a handshake attempt dials.
type ipFamily int

const (
	// familyDefault keeps the historical behaviour: IPv4 preferred, IPv6 only when the
	// host has no IPv4 address at all.
	familyDefault ipFamily = iota
	// familyIPv6 resolves and dials an IPv6 address only.
	familyIPv6
)

func (f ipFamily) String() string {
	if f == familyIPv6 {
		return "ipv6"
	}
	return "default"
}

var (
	// errSkipFamily means the alternative family is not usable (no AAAA record, no IPv6 on
	// the device, or it resolves to the address already tried). It is not a connection failure.
	errSkipFamily = errors.New("address family not available")
	errNoIPv6     = errors.New("no IPv6 address for host")
)

const (
	// ipv6PreferenceTTL is how long a successful IPv6 fallback keeps IPv6 first.
	ipv6PreferenceTTL = 5 * time.Minute
	// familySplitThreshold: a budget longer than this is split between the two families,
	// so a long timeout on a dead IPv4 path cannot starve the IPv6 attempt.
	familySplitThreshold = 5 * time.Second
)

// ipv6PreferredUntil holds a unix-nano deadline; while it is in the future IPv6 is tried first.
var ipv6PreferredUntil atomic.Int64

func familyOrder(now time.Time) []ipFamily {
	if now.UnixNano() < ipv6PreferredUntil.Load() {
		return []ipFamily{familyIPv6, familyDefault}
	}
	return []ipFamily{familyDefault, familyIPv6}
}

func rememberFamilySuccess(f ipFamily, now time.Time) {
	if f == familyIPv6 {
		ipv6PreferredUntil.Store(now.Add(ipv6PreferenceTTL).UnixNano())
		return
	}
	ipv6PreferredUntil.Store(0)
}

// endpointIsIPLiteral reports whether host:port already names a single IP address, in which
// case there is no second address family to fall back to.
func endpointIsIPLiteral(hostPort string) bool {
	host, _, err := net.SplitHostPort(hostPort)
	if err != nil {
		return false
	}
	return net.ParseIP(strings.Trim(host, "[]")) != nil
}

func isWebSocketEndpoint(ep string) bool {
	return strings.HasPrefix(ep, "wss://") || strings.HasPrefix(ep, "ws://")
}

// ActiveFamily reports "ipv4" or "ipv6" for the address the current session was
// established over (empty before a successful Handshake).
func (c *Client) ActiveFamily() string {
	return c.activeFamily
}

// lookupIPv6Func resolves host to IPv6 addresses. Replaced in tests.
var lookupIPv6Func = defaultLookupIPv6

// ipv6DNSServers are tried in order: IPv6 resolvers first (they stay reachable when the IPv4
// path is dead), then IPv4 ones for networks where only the server's IPv4 route is filtered.
var ipv6DNSServers = []string{
	"[2001:4860:4860::8888]:53",
	"[2606:4700:4700::1111]:53",
	"[2620:fe::fe]:53",
	"[2a02:6b8::feed:0ff]:53",
	"8.8.8.8:53",
	"1.1.1.1:53",
	"77.88.8.8:53",
}

func defaultLookupIPv6(ctx context.Context, host string, protect func(fd int) error) ([]net.IP, error) {
	var lastErr error
	for _, srv := range ipv6DNSServers {
		if ctx.Err() != nil {
			break
		}
		srv := srv
		r := &net.Resolver{
			PreferGo: true,
			Dial: func(dctx context.Context, _, _ string) (net.Conn, error) {
				d := net.Dialer{Timeout: 1500 * time.Millisecond}
				if protect != nil {
					d.Control = protectControl(protect)
				}
				return d.DialContext(dctx, "udp", srv)
			},
		}
		qctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
		ips, err := r.LookupIP(qctx, "ip6", host)
		cancel()
		if err == nil && len(ips) > 0 {
			return ips, nil
		}
		lastErr = err
	}
	// Last resort: the system resolver, still bounded by the caller's deadline.
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip6", host)
	if err == nil && len(ips) > 0 {
		return ips, nil
	}
	if err != nil {
		lastErr = err
	}
	if lastErr == nil {
		lastErr = errNoIPv6
	}
	return nil, lastErr
}

func protectControl(protect func(fd int) error) func(network, address string, rc syscall.RawConn) error {
	return func(_, _ string, rc syscall.RawConn) error {
		var protErr error
		if err := rc.Control(func(fd uintptr) {
			protErr = protect(int(fd))
		}); err != nil {
			return err
		}
		return protErr
	}
}

// resolveIPv6HostPort returns host:port with an IPv6 address for hostPort, or an error
// wrapping errNoIPv6. IP literals are returned as-is when they are IPv6.
func resolveIPv6HostPort(
	hostPort string,
	nativeResolve func(string) string,
	protect func(fd int) error,
	timeout time.Duration,
) (string, error) {
	host, port, err := net.SplitHostPort(hostPort)
	if err != nil {
		return "", fmt.Errorf("parse %q: %w", hostPort, err)
	}
	host = strings.Trim(host, "[]")
	if ip := net.ParseIP(host); ip != nil {
		if ip.To4() == nil {
			return net.JoinHostPort(ip.String(), port), nil
		}
		return "", fmt.Errorf("%s is an IPv4 literal: %w", host, errNoIPv6)
	}

	// The OS resolver (carrier DNS, Private DNS) may already answer with an IPv6 address.
	if nativeResolve != nil {
		if s := strings.TrimSpace(nativeResolve(host)); s != "" {
			if ip := net.ParseIP(s); ip != nil && ip.To4() == nil {
				return net.JoinHostPort(ip.String(), port), nil
			}
		}
	}

	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	ips, err := lookupIPv6Func(ctx, host, protect)
	if err != nil || len(ips) == 0 {
		return "", fmt.Errorf("lookup AAAA for %s: %v: %w", host, err, errNoIPv6)
	}
	for _, ip := range ips {
		if ip.To4() == nil {
			return net.JoinHostPort(ip.String(), port), nil
		}
	}
	return "", fmt.Errorf("no IPv6 in answer for %s: %w", host, errNoIPv6)
}

// resolveIPv6Target resolves hostPort to an IPv6 target for this client. Tests may replace
// the resolver through c.resolveIPv6.
func (c *Client) resolveIPv6Target(hostPort string, timeout time.Duration) (string, error) {
	if c.resolveIPv6 != nil {
		return c.resolveIPv6(hostPort, timeout)
	}
	return resolveIPv6HostPort(hostPort, c.resolveHost, c.protectSocket, timeout)
}

func (c *Client) udpEndpointInUse() string {
	ep := c.cfg.ServerEndpoint
	if c.endpointOverride != "" {
		ep = c.endpointOverride
	}
	return ep
}

func (c *Client) tlsEndpointInUse() string {
	tlsEP := c.cfg.TLSEndpoint
	if c.endpointOverride != "" && c.transportPref == "tls" {
		tlsEP = c.endpointOverride
	}
	return tlsEP
}

func familyBudget(total time.Duration) time.Duration {
	if total > familySplitThreshold {
		return total / 2
	}
	return total
}

func joinFamilyErrors(first, next error) error {
	if first == nil {
		return next
	}
	return fmt.Errorf("%v; IPv6/IPv4 retry: %w", first, next)
}

// handshakeUDPFamilies runs the UDP handshake over the default address and, if that fails,
// over IPv6 (or IPv6 first while a recent fallback is remembered).
func (c *Client) handshakeUDPFamilies(
	initPkt *protocol.HandshakeInit,
	clientEph, clientStaticKP *crypto.KeyPair,
	serverStaticPub interface{ Bytes() []byte },
	pskBytes []byte,
	budget time.Duration,
) error {
	if endpointIsIPLiteral(c.udpEndpointInUse()) {
		return c.handshakeUDP(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, budget, familyDefault)
	}
	per := familyBudget(budget)
	var firstErr error
	for _, fam := range familyOrder(time.Now()) {
		err := c.handshakeUDP(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, per, fam)
		if err == nil {
			rememberFamilySuccess(fam, time.Now())
			if fam == familyIPv6 && firstErr != nil {
				log.Printf("astravpn: UDP handshake succeeded over IPv6 after the default address failed: %v", firstErr)
			}
			return nil
		}
		if errors.Is(err, errSkipFamily) {
			continue
		}
		firstErr = joinFamilyErrors(firstErr, err)
	}
	if firstErr == nil {
		firstErr = errors.New("UDP handshake failed: no usable address")
	}
	return firstErr
}

// handshakeTLSFamilies does the same for direct TLS endpoints. WebSocket endpoints and IP
// literals are dialled exactly as before: Go's dialer already races both families for
// hostnames, and a literal has only one family.
func (c *Client) handshakeTLSFamilies(
	initPkt *protocol.HandshakeInit,
	clientEph, clientStaticKP *crypto.KeyPair,
	serverStaticPub interface{ Bytes() []byte },
	pskBytes []byte,
	timeout time.Duration,
) error {
	tlsEP := c.tlsEndpointInUse()
	if tlsEP == "" || isWebSocketEndpoint(tlsEP) || endpointIsIPLiteral(dialTargetAddr(tlsEP)) {
		return c.handshakeTLS(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, timeout, familyDefault)
	}
	per := familyBudget(timeout)
	var firstErr error
	for _, fam := range familyOrder(time.Now()) {
		err := c.handshakeTLS(initPkt, clientEph, clientStaticKP, serverStaticPub, pskBytes, per, fam)
		if err == nil {
			rememberFamilySuccess(fam, time.Now())
			if fam == familyIPv6 && firstErr != nil {
				log.Printf("astravpn: TLS handshake succeeded over IPv6 after the default address failed: %v", firstErr)
			}
			return nil
		}
		if errors.Is(err, errSkipFamily) {
			continue
		}
		firstErr = joinFamilyErrors(firstErr, err)
	}
	if firstErr == nil {
		firstErr = errors.New("TLS handshake failed: no usable address")
	}
	return firstErr
}

// dialTargetForEndpointFamily returns the host:port to dial for endpoint in the given family.
func (c *Client) dialTargetForEndpointFamily(endpoint string, timeout time.Duration, fam ipFamily) (string, error) {
	if fam != familyIPv6 {
		return c.dialTargetForEndpoint(endpoint, timeout)
	}
	target, err := c.resolveIPv6Target(dialTargetAddr(endpoint), timeout)
	if err != nil {
		return "", fmt.Errorf("%w: %v", errSkipFamily, err)
	}
	return target, nil
}

func familyOfTarget(hostPort string) string {
	host, _, err := net.SplitHostPort(hostPort)
	if err != nil {
		return ""
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	if ip == nil {
		return ""
	}
	if ip.To4() != nil {
		return "ipv4"
	}
	return "ipv6"
}
