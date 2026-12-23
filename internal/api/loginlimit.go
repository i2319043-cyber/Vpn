package api

import (
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Brute-force protection for POST /api/auth/login. Failures are counted per client address
// (IPv6 clients are grouped by /64, so rotating the interface identifier does not reset the
// counter). After loginMaxFailures wrong passwords within loginFailWindow the address is locked
// out for loginLockout. Checking the lock happens before any password hashing, so a locked
// address also cannot burn server CPU.
const (
	loginMaxFailures = 5
	loginFailWindow  = 15 * time.Minute
	loginLockout     = 15 * time.Minute
	loginMaxTracked  = 10000
	// At most this many password hashes are computed at the same time. PBKDF2 is deliberately
	// slow, so an unbounded number of parallel logins would be a cheap way to stall the server.
	loginMaxConcurrent = 2
)

type loginEntry struct {
	failures    int
	windowStart time.Time
	lockedUntil time.Time
}

type loginLimiter struct {
	mu      sync.Mutex
	entries map[string]*loginEntry
	now     func() time.Time
}

func newLoginLimiter() *loginLimiter {
	return &loginLimiter{entries: make(map[string]*loginEntry), now: time.Now}
}

// allow reports whether the key may attempt a login; when it may not, retryAfter says how long
// the lock still lasts.
func (l *loginLimiter) allow(key string) (ok bool, retryAfter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	e := l.entries[key]
	if e == nil {
		return true, 0
	}
	if now.Before(e.lockedUntil) {
		return false, e.lockedUntil.Sub(now)
	}
	return true, 0
}

func (l *loginLimiter) fail(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	if len(l.entries) >= loginMaxTracked {
		l.purgeLocked(now)
	}
	e := l.entries[key]
	if e == nil {
		if len(l.entries) >= loginMaxTracked {
			return // table full of live entries: fail open rather than evict an active lock
		}
		e = &loginEntry{windowStart: now}
		l.entries[key] = e
	}
	if now.Sub(e.windowStart) > loginFailWindow {
		e.failures = 0
		e.windowStart = now
	}
	e.failures++
	if e.failures >= loginMaxFailures {
		e.lockedUntil = now.Add(loginLockout)
		e.failures = 0
		e.windowStart = now
	}
}

func (l *loginLimiter) success(key string) {
	l.mu.Lock()
	delete(l.entries, key)
	l.mu.Unlock()
}

func (l *loginLimiter) purgeLocked(now time.Time) {
	for k, e := range l.entries {
		if now.After(e.lockedUntil) && now.Sub(e.windowStart) > loginFailWindow {
			delete(l.entries, k)
		}
	}
}

// loginClientKey identifies the caller. The API listens on loopback behind Caddy, which sets
// X-Real-IP; that header is honoured only when the TCP peer is itself a loopback address, so a
// direct client cannot spoof its way around the limiter.
func loginClientKey(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(host)
	if ip != nil && ip.IsLoopback() {
		if real := net.ParseIP(strings.TrimSpace(r.Header.Get("X-Real-IP"))); real != nil {
			ip = real
		}
	}
	if ip == nil {
		return host
	}
	if v4 := ip.To4(); v4 != nil {
		return v4.String()
	}
	return ip.Mask(net.CIDRMask(64, 128)).String() + "/64"
}

// requestIsHTTPS is true for a direct TLS connection or when the reverse proxy says the client
// used HTTPS.
func requestIsHTTPS(r *http.Request) bool {
	return r.TLS != nil || strings.EqualFold(strings.TrimSpace(r.Header.Get("X-Forwarded-Proto")), "https")
}
