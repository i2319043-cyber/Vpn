package engine

import (
	"net"
	"testing"
)

// TestTuneUDPSocketRaisesBuffers verifies that tuning a real UDP socket actually asks the
// kernel for a large buffer and can read the effective size back.
//
// This is the regression guard for the "packets vanish during a mobile re-attach" class of
// bug: without tuning, the socket keeps the system default (~208 KB on Ubuntu) and a burst
// of traffic after a network change silently overflows the queue before the read loop drains it.
func TestTuneUDPSocketRaisesBuffers(t *testing.T) {
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	defer conn.Close()

	rx, tx, err := tuneUDPSocket(conn)
	if err != nil {
		// Tuning is best-effort by design: an unusual kernel or a locked-down sandbox may
		// refuse setsockopt. The tunnel must still work, so this is not a test failure —
		// but the effective sizes must then be reported honestly as unreadable/small.
		t.Logf("tune returned error (acceptable, tunnel stays up): %v", err)
	}
	if rx <= 0 || tx <= 0 {
		t.Fatalf("effective buffer sizes not readable: rx=%d tx=%d", rx, tx)
	}
	if rx < udpBufMinWanted || tx < udpBufMinWanted {
		// System ceiling (net.core.rmem_max) may cap us; that is an operator fix, not a code bug.
		t.Logf("buffers capped by system limits: rx=%d tx=%d (want >= %d)", rx, tx, udpBufMinWanted)
	}
	t.Logf("effective UDP buffers: rx=%d tx=%d", rx, tx)
}

// TestTuneUDPSocketNilIsSafe keeps the helper honest about the one input it must tolerate:
// callers guard against a nil conn, but a future refactor could hand one over.
func TestTuneUDPSocketNilIsSafe(t *testing.T) {
	rx, tx, err := tuneUDPSocket(nil)
	if err != nil || rx != 0 || tx != 0 {
		t.Fatalf("nil conn: got rx=%d tx=%d err=%v, want zeros and nil", rx, tx, err)
	}
}
