package tun

import (
	"encoding/binary"
	"io"
	"sync"
)

// VirtualTUN is an in-memory Layer-3 TUN device with built-in ICMPv4 Echo Responder
// for testing and sandbox diagnostics when root/CAP_NET_ADMIN is unavailable or for unit tests.
type VirtualTUN struct {
	name    string
	mtu     int
	localIP [4]byte
	rxCh    chan []byte
	txHook  func([]byte)
	closed  chan struct{}
	once    sync.Once
}

// NewVirtualTUN creates an in-memory TUN device.
// If autoICMPResponder is true, ICMP Echo Requests (ping) written to this TUN targeting localIP
// automatically generate ICMP Echo Replies readable from Read().
func NewVirtualTUN(name string, localIP [4]byte, mtu int, autoICMPResponder bool) *VirtualTUN {
	if mtu <= 0 {
		mtu = 1380
	}
	v := &VirtualTUN{
		name:    name,
		mtu:     mtu,
		localIP: localIP,
		rxCh:    make(chan []byte, 512),
		closed:  make(chan struct{}),
	}
	if autoICMPResponder {
		v.txHook = v.respondICMP
	}
	return v
}

func (v *VirtualTUN) Name() string { return v.name }
func (v *VirtualTUN) MTU() int     { return v.mtu }

// InjectPacket pushes a synthetic IPv4 packet into the TUN as if originating from the local OS kernel.
func (v *VirtualTUN) InjectPacket(pkt []byte) bool {
	cp := make([]byte, len(pkt))
	copy(cp, pkt)
	select {
	case <-v.closed:
		return false
	case v.rxCh <- cp:
		return true
	default:
		return false
	}
}

// Read reads outbound IP packets from the virtual interface.
func (v *VirtualTUN) Read(p []byte) (int, error) {
	select {
	case <-v.closed:
		return 0, io.EOF
	case pkt := <-v.rxCh:
		n := copy(p, pkt)
		return n, nil
	}
}

// Write delivers decrypted inbound IP packets to the virtual interface.
func (v *VirtualTUN) Write(p []byte) (int, error) {
	select {
	case <-v.closed:
		return 0, io.ErrClosedPipe
	default:
	}
	if v.txHook != nil {
		cp := make([]byte, len(p))
		copy(cp, p)
		v.txHook(cp)
	}
	return len(p), nil
}

// SetPacketSink registers an observer for packets delivered into Write().
func (v *VirtualTUN) SetPacketSink(fn func([]byte)) {
	v.txHook = fn
}

func (v *VirtualTUN) Close() error {
	v.once.Do(func() {
		close(v.closed)
	})
	return nil
}

// respondICMP replies to IPv4 ICMP Echo Request packets addressed to localIP.
func (v *VirtualTUN) respondICMP(pkt []byte) {
	if len(pkt) < 28 {
		return
	}
	if pkt[0]>>4 != 4 {
		return
	}
	ihl := int(pkt[0]&0x0f) * 4
	if len(pkt) < ihl+8 || pkt[9] != 1 { // Protocol 1 = ICMP
		return
	}
	var dst [4]byte
	copy(dst[:], pkt[16:20])
	if dst != v.localIP {
		return
	}
	icmp := pkt[ihl:]
	if icmp[0] != 8 { // Type 8 = Echo Request
		return
	}

	reply := make([]byte, len(pkt))
	copy(reply, pkt)
	// Swap src and dst IP
	copy(reply[12:16], pkt[16:20])
	copy(reply[16:20], pkt[12:16])
	// Recompute IPv4 header checksum
	reply[10] = 0
	reply[11] = 0
	ipSum := ipv4Checksum(reply[:ihl])
	binary.BigEndian.PutUint16(reply[10:12], ipSum)

	// Set ICMP Type = 0 (Echo Reply) and recompute ICMP checksum
	replyICMP := reply[ihl:]
	replyICMP[0] = 0
	replyICMP[2] = 0
	replyICMP[3] = 0
	icmpSum := ipv4Checksum(replyICMP)
	binary.BigEndian.PutUint16(replyICMP[2:4], icmpSum)

	v.InjectPacket(reply)
}

// BuildICMPEchoRequest constructs a valid raw IPv4 ICMP Echo Request packet for testing/diagnostics.
func BuildICMPEchoRequest(srcIP, dstIP [4]byte, seq uint16, payload []byte) []byte {
	totalLen := 20 + 8 + len(payload)
	pkt := make([]byte, totalLen)
	pkt[0] = 0x45 // IPv4, IHL=5 (20 bytes)
	pkt[1] = 0x00
	binary.BigEndian.PutUint16(pkt[2:4], uint16(totalLen))
	binary.BigEndian.PutUint16(pkt[4:6], seq)
	pkt[6] = 0x40 // Don't Fragment
	pkt[8] = 64   // TTL
	pkt[9] = 1    // Protocol = ICMP
	copy(pkt[12:16], srcIP[:])
	copy(pkt[16:20], dstIP[:])
	ipSum := ipv4Checksum(pkt[:20])
	binary.BigEndian.PutUint16(pkt[10:12], ipSum)

	icmp := pkt[20:]
	icmp[0] = 8 // Echo Request
	icmp[1] = 0
	binary.BigEndian.PutUint16(icmp[4:6], 0xA57A) // Identifier
	binary.BigEndian.PutUint16(icmp[6:8], seq)
	copy(icmp[8:], payload)
	icmpSum := ipv4Checksum(icmp)
	binary.BigEndian.PutUint16(icmp[2:4], icmpSum)

	return pkt
}

func ipv4Checksum(b []byte) uint16 {
	var sum uint32
	for i := 0; i+1 < len(b); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(b[i : i+2]))
	}
	if len(b)%2 == 1 {
		sum += uint32(b[len(b)-1]) << 8
	}
	for (sum >> 16) > 0 {
		sum = (sum & 0xffff) + (sum >> 16)
	}
	return ^uint16(sum)
}
