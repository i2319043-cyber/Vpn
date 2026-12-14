package engine

import (
	"testing"
	"time"
)

func TestAuthenticatedKeepalivePongReportsRTT(t *testing.T) {
	client := &Client{}
	sentAt := time.Unix(1_700_000_000, 0)
	client.lastKeepaliveSentNs.Store(sentAt.UnixNano())

	client.recordKeepalivePong(sentAt.Add(47 * time.Millisecond))
	if got := client.PingRTTMillis(); got != 47 {
		t.Fatalf("PingRTTMillis() = %d, want 47", got)
	}
	if got := client.lastKeepaliveSentNs.Load(); got != 0 {
		t.Fatalf("pending keepalive timestamp = %d, want cleared", got)
	}
}

func TestKeepalivePongWithoutPendingPingDoesNotChangeRTT(t *testing.T) {
	client := &Client{}
	client.lastKeepaliveRTTMillis.Store(23)

	client.recordKeepalivePong(time.Now())
	if got := client.PingRTTMillis(); got != 23 {
		t.Fatalf("unsolicited pong changed RTT to %d, want previous sample 23", got)
	}
}

func TestKeepaliveRTTRoundsSubMillisecondUp(t *testing.T) {
	client := &Client{}
	sentAt := time.Unix(1_700_000_000, 0)
	client.lastKeepaliveSentNs.Store(sentAt.UnixNano())

	client.recordKeepalivePong(sentAt.Add(400 * time.Microsecond))
	if got := client.PingRTTMillis(); got != 1 {
		t.Fatalf("sub-millisecond PingRTTMillis() = %d, want minimum 1", got)
	}
}
