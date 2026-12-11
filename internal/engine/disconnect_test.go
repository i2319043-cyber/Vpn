package engine

import (
	"net"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/protocol"
)

func TestServerDisconnectMarksTunnelDeadAndExitsTLSReader(t *testing.T) {
	const clientSessionID = 0x12345678

	clientSendKey := make([]byte, 32)
	serverSendKey := make([]byte, 32)
	for i := range clientSendKey {
		clientSendKey[i] = byte(i + 1)
		serverSendKey[i] = byte(i + 65)
	}
	var clientSendSalt, serverSendSalt [4]byte
	copy(clientSendSalt[:], []byte{1, 2, 3, 4})
	copy(serverSendSalt[:], []byte{5, 6, 7, 8})

	clientCipher, err := crypto.NewCipherSession(clientSendKey, serverSendKey, clientSendSalt, serverSendSalt)
	if err != nil {
		t.Fatal(err)
	}
	serverCipher, err := crypto.NewCipherSession(serverSendKey, clientSendKey, serverSendSalt, clientSendSalt)
	if err != nil {
		t.Fatal(err)
	}

	payload, err := protocol.PackInnerPayload(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	seq := serverCipher.NextSeq()
	header := protocol.DataHeader{
		Version:   protocol.ProtocolVersion,
		Type:      protocol.PacketDisconnect,
		SessionID: clientSessionID,
		Seq:       seq,
	}
	headerBytes := header.Encode()
	wire := append(headerBytes[:], serverCipher.Seal(seq, headerBytes[:], payload)...)

	clientConn, serverConn := net.Pipe()
	defer clientConn.Close()
	defer serverConn.Close()

	client := &Client{
		clientSessionID: clientSessionID,
		cipher:          clientCipher,
		deadCh:          make(chan struct{}),
		deadAfter:       time.Minute,
		stopCh:          make(chan struct{}),
		tlsStream:       newTLSFrameConn(clientConn),
	}
	serverStream := newTLSFrameConn(serverConn)

	client.wg.Add(1)
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		client.tlsReadLoop()
	}()

	if err := serverStream.WriteFrame(wire); err != nil {
		t.Fatalf("write authenticated server disconnect: %v", err)
	}

	select {
	case <-client.DeadCh():
	case <-time.After(time.Second):
		t.Fatal("server disconnect did not mark the tunnel dead")
	}
	select {
	case <-readerDone:
	case <-time.After(time.Second):
		t.Fatal("TLS reader did not exit after server disconnect")
	}
	if !client.IsDead() {
		t.Fatal("IsDead() must report true after an authenticated server disconnect")
	}
}
