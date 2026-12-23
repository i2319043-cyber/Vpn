package engine

import (
	"crypto/tls"
	"fmt"
	"log"
	"net"
)

// ipv4WildcardFallback maps the IPv6 wildcard listen address to the IPv4 one
// ("[::]:51820" -> "0.0.0.0:51820"). Listening on [::] gives a dual-stack socket (IPv4 and
// IPv6 clients), but a host with IPv6 disabled in the kernel refuses to bind it; the server
// must then keep working on IPv4 exactly as before instead of failing to start.
func ipv4WildcardFallback(addr string) (string, bool) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return "", false
	}
	if host == "::" || host == "[::]" {
		return net.JoinHostPort("0.0.0.0", port), true
	}
	return "", false
}

// listenUDPAddr opens the UDP socket for the tunnel, retrying on IPv4 only when an
// IPv6 wildcard address cannot be bound on this host.
func listenUDPAddr(addr string) (*net.UDPConn, error) {
	udpAddr, err := net.ResolveUDPAddr("udp", addr)
	if err != nil {
		return nil, fmt.Errorf("resolve UDP %s: %w", addr, err)
	}
	conn, err := net.ListenUDP("udp", udpAddr)
	if err == nil {
		return conn, nil
	}
	fallback, ok := ipv4WildcardFallback(addr)
	if !ok {
		return nil, fmt.Errorf("listen UDP %s: %w", addr, err)
	}
	log.Printf("[WARN] cannot listen on %s (%v); IPv6 is unavailable here, falling back to %s", addr, err, fallback)
	udpAddr, rerr := net.ResolveUDPAddr("udp", fallback)
	if rerr != nil {
		return nil, fmt.Errorf("resolve UDP %s: %w", fallback, rerr)
	}
	conn, err = net.ListenUDP("udp", udpAddr)
	if err != nil {
		return nil, fmt.Errorf("listen UDP %s: %w", fallback, err)
	}
	return conn, nil
}

// listenTLSAddr is listenUDPAddr's counterpart for the TCP/TLS fallback listener.
func listenTLSAddr(addr string, cfg *tls.Config) (net.Listener, error) {
	ln, err := tls.Listen("tcp", addr, cfg)
	if err == nil {
		return ln, nil
	}
	fallback, ok := ipv4WildcardFallback(addr)
	if !ok {
		return nil, fmt.Errorf("listen TLS %s: %w", addr, err)
	}
	log.Printf("[WARN] cannot listen on %s (%v); IPv6 is unavailable here, falling back to %s", addr, err, fallback)
	ln, err = tls.Listen("tcp", fallback, cfg)
	if err != nil {
		return nil, fmt.Errorf("listen TLS %s: %w", fallback, err)
	}
	return ln, nil
}
