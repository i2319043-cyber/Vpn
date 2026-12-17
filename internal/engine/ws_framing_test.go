package engine

import (
	"bytes"
	"io"
	"net"
	"testing"
	"time"
)

func TestWSClientPingUsesMaskedControlFrame(t *testing.T) {
	clientConn, peerConn := net.Pipe()
	defer clientConn.Close()
	defer peerConn.Close()

	client := newWSBinaryConn(clientConn, clientConn, true).(*wsBinaryConn)
	payload := []byte("keepalive")
	writeDone := make(chan error, 1)
	go func() { writeDone <- client.SendPing(payload) }()

	var header [2]byte
	if _, err := io.ReadFull(peerConn, header[:]); err != nil {
		t.Fatalf("read ping header: %v", err)
	}
	if header[0] != 0x89 {
		t.Fatalf("ping first byte = 0x%02x, want FIN+PING (0x89)", header[0])
	}
	if header[1] != 0x80|byte(len(payload)) {
		t.Fatalf("ping second byte = 0x%02x, want masked payload length %d", header[1], len(payload))
	}

	var mask [4]byte
	if _, err := io.ReadFull(peerConn, mask[:]); err != nil {
		t.Fatalf("read ping mask: %v", err)
	}
	masked := make([]byte, len(payload))
	if _, err := io.ReadFull(peerConn, masked); err != nil {
		t.Fatalf("read masked ping payload: %v", err)
	}
	for i := range masked {
		masked[i] ^= mask[i&3]
	}
	if !bytes.Equal(masked, payload) {
		t.Fatalf("unmasked ping payload = %q, want %q", masked, payload)
	}
	if err := <-writeDone; err != nil {
		t.Fatalf("send ping: %v", err)
	}
}

func TestWSServerRepliesToPingWithPong(t *testing.T) {
	clientConn, serverConn := net.Pipe()
	client := newWSBinaryConn(clientConn, clientConn, true).(*wsBinaryConn)
	server := newWSBinaryConn(serverConn, serverConn, false).(*wsBinaryConn)
	readDone := make(chan error, 1)
	go func() {
		_, err := server.Read(make([]byte, 1))
		readDone <- err
	}()

	payload := []byte("keepalive")
	writeDone := make(chan error, 1)
	go func() { writeDone <- client.SendPing(payload) }()

	var header [2]byte
	if _, err := io.ReadFull(clientConn, header[:]); err != nil {
		t.Fatalf("read pong header: %v", err)
	}
	if header[0] != 0x8A {
		t.Fatalf("pong first byte = 0x%02x, want FIN+PONG (0x8a)", header[0])
	}
	if header[1] != byte(len(payload)) {
		t.Fatalf("pong second byte = 0x%02x, want unmasked payload length %d", header[1], len(payload))
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(clientConn, got); err != nil {
		t.Fatalf("read pong payload: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatalf("pong payload = %q, want %q", got, payload)
	}
	if err := <-writeDone; err != nil {
		t.Fatalf("send ping: %v", err)
	}

	_ = clientConn.Close()
	_ = serverConn.Close()
	select {
	case <-readDone:
	case <-time.After(time.Second):
		t.Fatal("server read did not stop after the WebSocket closed")
	}
}
