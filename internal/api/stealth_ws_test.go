package api

import (
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
)

// The stealth tunnel must be invisible on every path except the one random secret that the
// signed manifest hands to a real client. A probe of the obvious paths has to look like a
// mistyped static file, not like a WebSocket endpoint.
func TestStealthTunnelPathIsSecret(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	srv := NewServer(st, (*engine.Server)(nil), true)
	h := srv.Handler()

	secret := st.GetSettings().WSTunnelPath
	if secret == "" || !strings.HasPrefix(secret, "/ws/") {
		t.Fatalf("expected a generated /ws/<random> path, got %q", secret)
	}
	if len(secret) < len("/ws/")+16 {
		t.Fatalf("secret path %q is too short to be unguessable", secret)
	}

	probes := []struct {
		path string
		want int
	}{
		{"/ws", http.StatusNotFound}, // no helpful 301 redirect to /ws/
		{"/ws/", http.StatusNotFound},
		{"/ws/admin", http.StatusNotFound},
		{"/ws/deadbeef000000000", http.StatusNotFound},
	}
	for _, p := range probes {
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, p.path, nil))
		if rec.Code != p.want {
			t.Errorf("GET %s = %d, want %d", p.path, rec.Code, p.want)
		}
	}

	// The real path must not answer 404: it goes through to the upgrade handler, which
	// rejects a non-WebSocket request with a non-404 status.
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, secret, nil))
	if rec.Code == http.StatusNotFound {
		t.Fatalf("secret path %s answered 404 — the hidden door is closed", secret)
	}

	// Legacy 2.8.0 clients still call the old public path; it must keep working so an update
	// never silently kills the only transport that survives their network.
	recLegacy := httptest.NewRecorder()
	h.ServeHTTP(recLegacy, httptest.NewRequest(http.MethodGet, "/api/tunnel/ws", nil))
	if recLegacy.Code == http.StatusNotFound {
		t.Fatalf("legacy path /api/tunnel/ws answered 404 — 2.8.0 clients would lose WS")
	}
}
