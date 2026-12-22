package engine

import (
	"bytes"
	"encoding/hex"
	"net"
	"net/netip"
	"path/filepath"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/protocol"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func TestHandshakeReplayCacheDecisions(t *testing.T) {
	c := newHandshakeReplayCache()
	now := time.Unix(1_700_000_000, 0)
	c.now = func() time.Time { return now }
	mac := [16]byte{1, 2, 3}

	if d, _ := c.begin(mac, "udp:1.1.1.1:1000"); d != hsNew {
		t.Fatalf("first init: got %v, want hsNew", d)
	}
	// Still being processed: a duplicate must not start a second session.
	if d, _ := c.begin(mac, "udp:1.1.1.1:1000"); d != hsDrop {
		t.Fatalf("duplicate while in progress: got %v, want hsDrop", d)
	}
	c.finish(mac, []byte("response"))
	d, resp := c.begin(mac, "udp:1.1.1.1:1000")
	if d != hsResend || string(resp) != "response" {
		t.Fatalf("retransmit from same address: got %v %q, want hsResend", d, resp)
	}
	if d, _ := c.begin(mac, "udp:6.6.6.6:1000"); d != hsDrop {
		t.Fatalf("replay from another address: got %v, want hsDrop", d)
	}
	now = now.Add(hsReplayTTL + time.Second)
	if d, _ := c.begin(mac, "udp:6.6.6.6:1000"); d != hsNew {
		t.Fatalf("after expiry: got %v, want hsNew", d)
	}
	if len(c.entries) != 1 {
		t.Fatalf("expired entries should be purged, have %d", len(c.entries))
	}
}

func TestHandshakeReplayCacheTTLCoversClockSkewWindow(t *testing.T) {
	// An init stamped at the far edge of the accepted window must still be remembered when its
	// timestamp finally ages out of that window.
	if hsReplayTTL < 2*MaxClockSkew {
		t.Fatalf("hsReplayTTL %v shorter than the replay window %v", hsReplayTTL, 2*MaxClockSkew)
	}
}

func TestServerResendsSameResponseAndDropsForeignReplay(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "secretpass")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	settings := st.GetSettings()
	prefix, _ := netip.ParsePrefix(settings.SubnetCIDR)
	srv, err := NewServer(st, "127.0.0.1:0", tun.NewVirtualTUN("replay-test", prefix.Addr().As4(), settings.MTU, true), "virtual-tun")
	if err != nil {
		t.Fatal(err)
	}
	srv.Start()
	defer srv.Close()
	serverAddr := srv.udpConn.LocalAddr().(*net.UDPAddr)

	peer, err := st.CreatePeer(store.CreatePeerRequest{Name: "replay", TrafficLimitGB: 1, ExpiresInDays: 1})
	if err != nil {
		t.Fatal(err)
	}
	psk, err := hex.DecodeString(peer.PresharedKeyHex)
	if err != nil {
		t.Fatal(err)
	}
	shortID, err := peer.ShortIDBytes()
	if err != nil {
		t.Fatal(err)
	}
	eph, err := crypto.GenerateKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	initPkt := &protocol.HandshakeInit{ClientSessionID: 0xABCD, Timestamp: time.Now().UTC().UnixNano()}
	copy(initPkt.PeerShortID[:], shortID[:])
	copy(initPkt.EphemeralPub[:], eph.PublicKey.Bytes())
	initPkt.MAC = crypto.ComputeMAC(psk, initPkt.BytesForMAC())
	wire := initPkt.Marshal()

	exchange := func(conn *net.UDPConn, wait time.Duration) []byte {
		t.Helper()
		if _, err := conn.WriteToUDP(wire, serverAddr); err != nil {
			t.Fatal(err)
		}
		_ = conn.SetReadDeadline(time.Now().Add(wait))
		buf := make([]byte, protocol.MaxPacketSize)
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			return nil
		}
		return append([]byte(nil), buf[:n]...)
	}

	victim, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer victim.Close()
	first := exchange(victim, 2*time.Second)
	if first == nil {
		t.Fatal("no response to the first handshake")
	}
	// Client retransmission: byte-identical response, still exactly one session.
	second := exchange(victim, 2*time.Second)
	if !bytes.Equal(first, second) {
		t.Fatal("retransmitted init must get the identical cached response")
	}
	if got := len(srv.ActiveSessions()); got != 1 {
		t.Fatalf("retransmission created %d sessions, want 1", got)
	}
	sessionBefore := srv.ActiveSessions()[0].SessionID

	// The same packet replayed from a different address must be ignored completely.
	attacker, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer attacker.Close()
	if resp := exchange(attacker, 500*time.Millisecond); resp != nil {
		t.Fatal("replayed init from a foreign address got a response")
	}
	sessions := srv.ActiveSessions()
	if len(sessions) != 1 || sessions[0].SessionID != sessionBefore {
		t.Fatalf("replay replaced the legitimate session: %+v", sessions)
	}
}
