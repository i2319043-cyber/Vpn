package crypto

import (
	"bytes"
	"testing"
)

func TestKeyExchangeAndCipherSession(t *testing.T) {
	clientStatic, err := GenerateKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	serverStatic, err := GenerateKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	clientEph, _ := GenerateKeyPair()
	serverEph, _ := GenerateKeyPair()

	ephClient, err := clientEph.PrivateKey.ECDH(serverEph.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	ephServer, err := serverEph.PrivateKey.ECDH(clientEph.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(ephClient, ephServer) {
		t.Fatal("ephemeral ECDH shared secret mismatch")
	}

	staticClient, _ := clientStatic.PrivateKey.ECDH(serverStatic.PublicKey)
	staticServer, _ := serverStatic.PrivateKey.ECDH(clientStatic.PublicKey)
	psk, _ := GenerateRandomBytes(32)
	transcript := []byte("handshake-transcript-v1")

	cSend, cRecv, cSendSalt, cRecvSalt, err := DeriveSessionKeys(ephClient, staticClient, psk, transcript, true)
	if err != nil {
		t.Fatal(err)
	}
	sSend, sRecv, sSendSalt, sRecvSalt, err := DeriveSessionKeys(ephServer, staticServer, psk, transcript, false)
	if err != nil {
		t.Fatal(err)
	}

	cliSess, err := NewCipherSession(cSend, cRecv, cSendSalt, cRecvSalt)
	if err != nil {
		t.Fatal(err)
	}
	srvSess, err := NewCipherSession(sSend, sRecv, sSendSalt, sRecvSalt)
	if err != nil {
		t.Fatal(err)
	}

	aad := []byte("16-byte-header!!")
	msg := []byte("secret IPv4 payload over AstraVPN")
	seq := cliSess.NextSeq()
	ct := cliSess.Seal(seq, aad, msg)

	opened, err := srvSess.Open(seq, aad, ct)
	if err != nil {
		t.Fatalf("Open failed: %v", err)
	}
	if !bytes.Equal(opened, msg) {
		t.Fatalf("decrypted mismatch: got %q, want %q", opened, msg)
	}

	// Anti-replay must reject duplicate sequence number
	if _, err := srvSess.Open(seq, aad, ct); err != ErrReplayDetected {
		t.Fatalf("expected ErrReplayDetected, got %v", err)
	}

	// Tampered AAD must fail AEAD authentication
	seq2 := cliSess.NextSeq()
	ct2 := cliSess.Seal(seq2, aad, msg)
	badAAD := []byte("tampered-header!")
	if _, err := srvSess.Open(seq2, badAAD, ct2); err != ErrAuthFailed {
		t.Fatalf("expected ErrAuthFailed on tampered header, got %v", err)
	}
}
