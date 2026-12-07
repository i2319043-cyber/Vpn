package engine

import (
	"net"
	"syscall"
)

// UDP socket buffer sizing.
//
// Why this exists: the phone sends a small keepalive every 20 s, but the moment the
// user opens a site the socket can receive a burst of large packets (video, a long
// page, a chat stream). The Linux default receive buffer (net.core.rmem_default,
// ~208 KB) and the default send buffer are easy to overflow during a scheduling
// hiccup, a mobile re-attach, or a brief CPU spike on a 1-vCPU VPS. A lost datagram
// inside a TCP stream is retransmitted (slow), but a lost handshake response or
// keepalive silently costs a reconnect — the "everything stalled for a second" feeling.
// Raising both buffers removes that class of loss before it starts.
const (
	// udpBufSize is requested from the kernel for both directions (receive and send).
	// The kernel silently caps the value at net.core.rmem_max / wmem_max, so asking for
	// more than the limit is harmless: we read back the effective size and log it.
	udpBufSize = 4 << 20 // 4 MiB

	// udpBufMinWanted is the smallest effective buffer considered healthy. Below this the
	// server prints a hint, because the fix is a sysctl, not more code.
	udpBufMinWanted = 1 << 20 // 1 MiB
)

// tuneUDPSocket asks the kernel for large socket buffers on a UDP socket.
//
// A tuning failure must never break the tunnel, so the error is returned for logging
// rather than treated as fatal: a surprising "still dropping packets" report can then be
// traced to a small rmem_max instead of guessed at.
func tuneUDPSocket(conn *net.UDPConn) (rx, tx int, err error) {
	if conn == nil {
		return 0, 0, nil
	}
	// Best effort in both directions independently: some kernels accept SO_RCVBUF but
	// reject SO_SNDBUF, and one rejection must not block the other.
	if e := conn.SetReadBuffer(udpBufSize); e != nil {
		err = e
	}
	if e := conn.SetWriteBuffer(udpBufSize); e != nil && err == nil {
		err = e
	}
	return effectiveUDPBuffers(conn)
}

// effectiveUDPBuffers reads back what the kernel actually granted. Linux reports double the
// value that was passed to setsockopt (it accounts for per-packet bookkeeping), so the
// numbers here are larger than udpBufSize even when the request was honoured exactly.
//
// Read failures are returned, not fatal: this is telemetry for the panel and the log,
// never a reason to refuse to start a working tunnel.
func effectiveUDPBuffers(conn *net.UDPConn) (rx, tx int, err error) {
	if conn == nil {
		return 0, 0, nil
	}
	raw, err := conn.SyscallConn()
	if err != nil {
		return 0, 0, err
	}
	var rxVal, txVal int
	var sockErr error
	if ctrlErr := raw.Control(func(fd uintptr) {
		if v, e := syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_RCVBUF); e == nil {
			rxVal = v
		} else {
			sockErr = e
		}
		if v, e := syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_SNDBUF); e == nil {
			txVal = v
		} else if sockErr == nil {
			sockErr = e
		}
	}); ctrlErr != nil {
		return 0, 0, ctrlErr
	}
	return rxVal, txVal, sockErr
}
