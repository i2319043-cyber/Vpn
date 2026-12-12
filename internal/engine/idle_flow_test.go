package engine

import (
	"bytes"
	"encoding/binary"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

// webSocketPingObserverConn records the first byte of each WebSocket frame header seen by the
// server side of the WSS test. serveTLSClient reads every frame header as a two-byte read.
type webSocketPingObserverConn struct {
	net.Conn
	pings chan<- struct{}
}

func (c *webSocketPingObserverConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 && len(p) == 2 && p[0]&0x0f == 0x09 {
		select {
		case c.pings <- struct{}{}:
		default:
		}
	}
	return n, err
}

// This is a packet-forwarding test, not a TCP stack or browser simulation. Two distinct
// synthetic IPv4/TCP flows share the same encrypted tunnel; after a keepalive-length idle
// interval each can still deliver data in both directions.
func TestIndependentTCPPacketsAfterTunnelIdle(t *testing.T) {
	for _, mode := range []string{"udp", "tls", "ws", "wss"} {
		t.Run(mode, func(t *testing.T) {
			t.Parallel()
			st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test")
			if err != nil {
				t.Fatal(err)
			}
			defer st.Close()
			peer, err := st.CreatePeer(store.CreatePeerRequest{Name: "idle-test", TrafficLimitGB: 1, ExpiresInDays: 1})
			if err != nil {
				t.Fatal(err)
			}
			cfg, err := st.ExportClientProfile(peer.ID)
			if err != nil {
				t.Fatal(err)
			}
			vip, err := netip.ParseAddr(cfg.AssignedIP)
			if err != nil {
				t.Fatal(err)
			}
			serverTun := tun.NewVirtualTUN("server", [4]byte{10, 8, 0, 1}, cfg.MTU, false)
			receivedByServer := make(chan []byte, 8)
			serverTun.SetPacketSink(func(p []byte) { receivedByServer <- p })
			srv, err := NewServer(st, "127.0.0.1:0", serverTun, "virtual-tun")
			if err != nil {
				t.Fatal(err)
			}
			if mode == "tls" {
				if err := srv.EnableTLSFallback("127.0.0.1:0"); err != nil {
					t.Fatal(err)
				}
			}
			srv.Start()
			defer srv.Close()
			_, udpPort, err := net.SplitHostPort(srv.UDPAddr())
			if err != nil {
				t.Fatal(err)
			}
			cfg.ServerEndpoint = net.JoinHostPort("127.0.0.1", udpPort)
			if mode == "tls" {
				cfg.TLSEndpoint = srv.TLSAddr()
			}
			var observedWSPing chan struct{}
			if mode == "wss" {
				observedWSPing = make(chan struct{}, 1)
				proxy := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					hijacker, ok := w.(http.Hijacker)
					if !ok {
						t.Error("TLS test server does not support HTTP hijacking")
						return
					}
					conn, rw, err := hijacker.Hijack()
					if err != nil {
						t.Errorf("hijack WSS connection: %v", err)
						return
					}
					if _, err := rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"); err != nil {
						conn.Close()
						t.Errorf("write WSS upgrade: %v", err)
						return
					}
					if err := rw.Flush(); err != nil {
						conn.Close()
						t.Errorf("flush WSS upgrade: %v", err)
						return
					}
					observed := &webSocketPingObserverConn{Conn: conn, pings: observedWSPing}
					srv.ServeHijackedStream(observed)
				}))
				defer proxy.Close()
				cfg.ServerEndpoint = "127.0.0.1:9"
				cfg.TLSEndpoint = "wss://" + strings.TrimPrefix(proxy.URL, "https://") + "/api/tunnel/ws"
			}
			if mode == "ws" {
				ln, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer ln.Close()
				go func() {
					conn, err := ln.Accept()
					if err != nil {
						return
					}
					buf := make([]byte, 2048)
					if _, err := conn.Read(buf); err != nil {
						conn.Close()
						return
					}
					if _, err := conn.Write([]byte("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")); err != nil {
						conn.Close()
						return
					}
					srv.ServeHijackedStream(conn)
				}()
				cfg.ServerEndpoint = "127.0.0.1:9"
				cfg.TLSEndpoint = "ws://" + ln.Addr().String() + "/api/tunnel/ws"
			}
			clientTun := tun.NewVirtualTUN("client", vip.As4(), cfg.MTU, false)
			receivedByClient := make(chan []byte, 8)
			clientTun.SetPacketSink(func(p []byte) { receivedByClient <- p })
			cli, err := NewClient(cfg, "", clientTun)
			if err != nil {
				t.Fatal(err)
			}
			defer cli.Close()
			transport := mode
			if mode == "ws" || mode == "wss" {
				transport = "tls"
			}
			cli.SetTransportMode(transport)
			if err := cli.Handshake(5 * time.Second); err != nil {
				t.Fatal(err)
			}
			if cli.ActiveTransport() != transport {
				t.Fatalf("transport = %q", cli.ActiveTransport())
			}
			if err := cli.StartForwarding(); err != nil {
				t.Fatal(err)
			}

			packet := func(src, dst [4]byte, sport, dport uint16, data string) []byte {
				p := make([]byte, 40+len(data))
				p[0] = 0x45
				p[8] = 64
				p[9] = 6
				binary.BigEndian.PutUint16(p[2:4], uint16(len(p)))
				copy(p[12:16], src[:])
				copy(p[16:20], dst[:])
				binary.BigEndian.PutUint16(p[20:22], sport)
				binary.BigEndian.PutUint16(p[22:24], dport)
				p[32] = 0x50
				p[33] = 0x18
				copy(p[40:], data)
				return p
			}
			remoteA := [4]byte{203, 0, 113, 10}
			remoteB := [4]byte{203, 0, 113, 20}
			send := func(src, dst [4]byte, sport, dport uint16, data string) {
				t.Helper()
				p := packet(src, dst, sport, dport, data)
				if !clientTun.InjectPacket(p) {
					t.Fatal("client tun queue full")
				}
				select {
				case got := <-receivedByServer:
					if !bytes.Equal(got, p) {
						t.Fatal("client-to-server packet changed")
					}
				case <-time.After(3 * time.Second):
					t.Fatal("client-to-server packet timed out")
				}
				reply := packet(dst, src, dport, sport, "reply:"+data)
				if !serverTun.InjectPacket(reply) {
					t.Fatal("server tun queue full")
				}
				select {
				case got := <-receivedByClient:
					if !bytes.Equal(got, reply) {
						t.Fatal("server-to-client packet changed")
					}
				case <-time.After(3 * time.Second):
					t.Fatal("server-to-client packet timed out")
				}
			}
			send(vip.As4(), remoteA, 40001, 443, "flow-A-before-idle")
			// The watchdog fires on its next 10-second tick after 30 seconds of silence.
			// Let the WSS case cross that window so we prove the server answered idle
			// keepalives; sending another data packet first would refresh LastPong and hide a
			// broken keepalive response path (the exact failure seen in the Android journal).
			idle := 11 * time.Second
			if mode == "ws" || mode == "wss" {
				idle = 35 * time.Second
			}
			if n, err := strconv.Atoi(os.Getenv("ASTRAVPN_IDLE_TEST_SECONDS")); err == nil && n >= 11 && n <= 600 {
				idle = time.Duration(n) * time.Second
			}
			t.Logf("idle duration: %v", idle)
			time.Sleep(idle)
			if cli.IsDead() {
				t.Fatal("tunnel was declared dead during idle keepalives")
			}
			if mode == "wss" {
				select {
				case <-observedWSPing:
				default:
					t.Fatal("client did not send a WebSocket control ping while idle")
				}
			}
			lastPong := cli.LastPong()
			if lastPong.IsZero() || time.Since(lastPong) > 2*keepaliveInterval {
				t.Fatalf("no authenticated server frame during idle: last frame %v ago", time.Since(lastPong))
			}
			send(vip.As4(), remoteB, 40002, 443, "flow-B-after-idle")
			send(vip.As4(), remoteA, 40001, 443, "flow-A-resumed")
			if cli.IsDead() {
				t.Fatal("tunnel was declared dead")
			}
		})
	}
}
