package engine

import (
	"sync"
	"time"
)

// Handshake replay protection.
//
// A HandshakeInit is accepted for ±MaxClockSkew around the server clock, and its PSK MAC is the
// only thing tying it to the peer. Without a memory of seen packets, anyone who can observe a
// valid init on the wire could replay it inside that window; every replay made the server
// create a fresh session and drop the real client's one.
//
// The cache remembers the MAC of every accepted init together with the address it came from and
// the response that was sent. A byte-identical init is handled like this:
//   - from the same address, after the response exists: the cached response is sent again. The
//     client legitimately retransmits its init every 500 ms until a response arrives, so this
//     must keep working (and now also keeps the client and the server on the same session keys
//     when the first response was merely slow).
//   - anything else (another address, or still being processed): silently dropped.
const (
	hsReplayTTL        = 2*MaxClockSkew + 10*time.Second
	hsReplayMaxEntries = 50000
	hsReplayPurgeEvery = 30 * time.Second
)

type hsReplayDecision int

const (
	hsNew hsReplayDecision = iota
	hsResend
	hsDrop
)

type hsReplayEntry struct {
	remote  string
	resp    []byte
	expires time.Time
}

type handshakeReplayCache struct {
	mu        sync.Mutex
	entries   map[[16]byte]*hsReplayEntry
	lastPurge time.Time
	now       func() time.Time
}

func newHandshakeReplayCache() *handshakeReplayCache {
	return &handshakeReplayCache{entries: make(map[[16]byte]*hsReplayEntry), now: time.Now}
}

// begin classifies an init. remote must identify the sender including the transport, for
// example "udp:1.2.3.4:5000". For hsNew the init is reserved until finish is called (or it
// expires); for hsResend the cached response is returned.
func (c *handshakeReplayCache) begin(mac [16]byte, remote string) (hsReplayDecision, []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	if now.Sub(c.lastPurge) > hsReplayPurgeEvery {
		c.purgeLocked(now)
	}
	if e, ok := c.entries[mac]; ok && now.Before(e.expires) {
		if e.resp != nil && e.remote == remote {
			return hsResend, append([]byte(nil), e.resp...)
		}
		return hsDrop, nil
	}
	if len(c.entries) >= hsReplayMaxEntries {
		c.purgeLocked(now)
	}
	if len(c.entries) < hsReplayMaxEntries {
		c.entries[mac] = &hsReplayEntry{remote: remote, expires: now.Add(hsReplayTTL)}
	}
	// A full table of live entries fails open: only MAC-valid inits are ever stored, so this
	// needs tens of thousands of genuine handshakes inside three minutes.
	return hsNew, nil
}

// finish records the response sent for a reserved init.
func (c *handshakeReplayCache) finish(mac [16]byte, resp []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if e, ok := c.entries[mac]; ok {
		e.resp = append([]byte(nil), resp...)
	}
}

func (c *handshakeReplayCache) purgeLocked(now time.Time) {
	c.lastPurge = now
	for k, e := range c.entries {
		if !now.Before(e.expires) {
			delete(c.entries, k)
		}
	}
}
