package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
)

// A freshly built client profile must point at the SECRET websocket path. Emitting the public
// /api/tunnel/ws in a profile would hand DPI the exact URL to fingerprint.
func TestProfileUsesSecretWSPath(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	peer, _, err := st.ActivateTelegramTrial(555111, "prof_user", "Prof")
	if err != nil {
		t.Fatalf("trial: %v", err)
	}
	secret := st.GetSettings().WSTunnelPath
	if secret == "" {
		t.Fatal("store did not generate a ws tunnel path")
	}

	// The demo stand advertises a WebSocket profile; that is the branch that rewrites TLSEndpoint.
	if _, err := st.UpdateSettings("Sweden", "127.0.0.1:9", []string{"1.1.1.1"}, 1400, true, "", "ws://127.0.0.1:8081"); err != nil {
		t.Fatalf("update settings: %v", err)
	}

	// The live manifest must advertise the exact hidden route the Android client will probe.
	manifest, err := st.BuildClientManifestForRequestHost(peer.SubscriptionToken, "demo.example.lhr.life", true)
	if err != nil {
		t.Fatalf("build manifest: %v", err)
	}
	wantManifestEndpoint := "wss://demo.example.lhr.life" + secret
	if manifest.WSEndpoint != wantManifestEndpoint {
		t.Fatalf("manifest ws_endpoint = %q, want %q", manifest.WSEndpoint, wantManifestEndpoint)
	}

	srv := NewServer(st, (*engine.Server)(nil), true)
	h := srv.Handler()

	// /api/peers/{id}/config is the admin/config endpoint that builds the profile handed to a
	// client (QR code, demo stand, manual import). Auth is off in this test server.
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/api/peers/"+peer.ID+"/config", nil)
	req.Host = "astravpn79.duckdns.org"
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("config endpoint answered %d: %s", rec.Code, rec.Body.String()[:200])
	}
	body := rec.Body.String()
	if strings.Contains(body, "/api/tunnel/ws") {
		t.Fatalf("profile leaks the public tunnel path:\n%s", body)
	}
	if !strings.Contains(body, secret) {
		var pretty map[string]any
		_ = json.Unmarshal([]byte(body), &pretty)
		t.Fatalf("profile does not carry the secret path %q", secret)
	}
}
