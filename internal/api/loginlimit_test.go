package api

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func TestLoginLimiterLocksAfterRepeatedFailures(t *testing.T) {
	l := newLoginLimiter()
	now := time.Unix(1_700_000_000, 0)
	l.now = func() time.Time { return now }

	for i := 0; i < loginMaxFailures-1; i++ {
		l.fail("1.2.3.4")
		if ok, _ := l.allow("1.2.3.4"); !ok {
			t.Fatalf("locked too early after %d failures", i+1)
		}
	}
	l.fail("1.2.3.4")
	ok, retry := l.allow("1.2.3.4")
	if ok || retry <= 0 || retry > loginLockout {
		t.Fatalf("expected lockout, got ok=%v retry=%v", ok, retry)
	}
	if ok, _ := l.allow("5.6.7.8"); !ok {
		t.Fatal("another address must not be affected")
	}
	now = now.Add(loginLockout + time.Second)
	if ok, _ := l.allow("1.2.3.4"); !ok {
		t.Fatal("lock must expire")
	}
}

func TestLoginLimiterWindowAndSuccessReset(t *testing.T) {
	l := newLoginLimiter()
	now := time.Unix(1_700_000_000, 0)
	l.now = func() time.Time { return now }

	for i := 0; i < loginMaxFailures-1; i++ {
		l.fail("a")
	}
	now = now.Add(loginFailWindow + time.Second) // old failures age out
	l.fail("a")
	if ok, _ := l.allow("a"); !ok {
		t.Fatal("failures outside the window must not count")
	}
	for i := 0; i < loginMaxFailures-2; i++ {
		l.fail("a")
	}
	l.success("a")
	l.fail("a")
	if ok, _ := l.allow("a"); !ok {
		t.Fatal("a successful login must reset the counter")
	}
}

func TestLoginClientKey(t *testing.T) {
	mk := func(remote, realIP string) *http.Request {
		r := httptest.NewRequest(http.MethodPost, "/api/auth/login", nil)
		r.RemoteAddr = remote
		if realIP != "" {
			r.Header.Set("X-Real-IP", realIP)
		}
		return r
	}
	if got := loginClientKey(mk("127.0.0.1:5555", "203.0.113.9")); got != "203.0.113.9" {
		t.Fatalf("behind the local proxy the real client must be used, got %s", got)
	}
	if got := loginClientKey(mk("198.51.100.7:4444", "203.0.113.9")); got != "198.51.100.7" {
		t.Fatalf("X-Real-IP from a direct client must be ignored, got %s", got)
	}
	a := loginClientKey(mk("127.0.0.1:1", "2001:db8:1:2:aaaa:bbbb:cccc:dddd"))
	b := loginClientKey(mk("127.0.0.1:1", "2001:db8:1:2:1111:2222:3333:4444"))
	if a != b || !strings.HasSuffix(a, "/64") {
		t.Fatalf("IPv6 clients must be grouped by /64: %s vs %s", a, b)
	}
}

func newLoginTestServer(t *testing.T) *Server {
	t.Helper()
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "right-password")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	settings := st.GetSettings()
	prefix, _ := netip.ParsePrefix(settings.SubnetCIDR)
	vpn, err := engine.NewServer(st, "127.0.0.1:0", tun.NewVirtualTUN("login-test", prefix.Addr().As4(), settings.MTU, false), "test")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { vpn.Close() })
	return NewServer(st, vpn, false)
}

func postLogin(h http.Handler, password string, mutate func(*http.Request)) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, "/api/auth/login", bytes.NewBufferString(`{"password":"`+password+`"}`))
	req.RemoteAddr = "198.51.100.20:4000"
	if mutate != nil {
		mutate(req)
	}
	res := httptest.NewRecorder()
	h.ServeHTTP(res, req)
	return res
}

func TestLoginEndpointLocksOutBruteForceAndSetsSecureCookie(t *testing.T) {
	server := newLoginTestServer(t)
	h := server.Handler()

	for i := 0; i < loginMaxFailures; i++ {
		if res := postLogin(h, "wrong", nil); res.Code != http.StatusUnauthorized {
			t.Fatalf("attempt %d: got %d, want 401", i+1, res.Code)
		}
	}
	res := postLogin(h, "right-password", nil)
	if res.Code != http.StatusTooManyRequests || res.Header().Get("Retry-After") == "" {
		t.Fatalf("locked address must get 429 + Retry-After even with the right password, got %d", res.Code)
	}

	// A different address can still log in; over HTTPS the cookie must be Secure.
	res = postLogin(h, "right-password", func(r *http.Request) {
		r.RemoteAddr = "198.51.100.99:4000"
		r.Header.Set("X-Forwarded-Proto", "https")
	})
	if res.Code != http.StatusOK {
		t.Fatalf("login from a clean address failed: %d %s", res.Code, res.Body.String())
	}
	var secure, httpOnly bool
	for _, c := range res.Result().Cookies() {
		if c.Name == authCookieName {
			secure, httpOnly = c.Secure, c.HttpOnly
		}
	}
	if !secure || !httpOnly {
		t.Fatalf("session cookie flags: Secure=%v HttpOnly=%v, want both true over HTTPS", secure, httpOnly)
	}

	// Plain HTTP (local access) keeps working: the cookie is not marked Secure there.
	res = postLogin(h, "right-password", func(r *http.Request) { r.RemoteAddr = "198.51.100.100:4000" })
	for _, c := range res.Result().Cookies() {
		if c.Name == authCookieName && c.Secure {
			t.Fatal("cookie must not be Secure over plain HTTP, the browser would drop it")
		}
	}
}

func TestExpiredSessionsArePurged(t *testing.T) {
	server := newLoginTestServer(t)
	server.tokens["old"] = time.Now().Add(-time.Hour)
	server.tokens["live"] = time.Now().Add(time.Hour)
	server.purgeExpiredSessions()
	if _, ok := server.tokens["old"]; ok {
		t.Fatal("expired session survived the purge")
	}
	if _, ok := server.tokens["live"]; !ok {
		t.Fatal("live session was purged")
	}

	server.tokens["stale"] = time.Now().Add(-time.Minute)
	req := httptest.NewRequest(http.MethodGet, "/api/overview", nil)
	req.Header.Set("Authorization", "Bearer stale")
	if server.hasValidSession(req) {
		t.Fatal("expired token accepted")
	}
	if _, ok := server.tokens["stale"]; ok {
		t.Fatal("expired token must be dropped when it is presented")
	}
}
