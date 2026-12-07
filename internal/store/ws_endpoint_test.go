package store

import (
	"path/filepath"
	"strings"
	"testing"
)

// The manifest must advertise a real wss:// URL on the public host with the random path, and
// nothing at all when the operator has not configured a front door.
func TestManifestWSEndpoint(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer st.Close()

	peer, _, err := st.ActivateTelegramTrial(424242, "ws_user", "WS")
	if err != nil {
		t.Fatalf("trial: %v", err)
	}
	m, err := st.BuildClientManifestForRequestHost(peer.SubscriptionToken, "astravpn79.duckdns.org", true)
	if err != nil {
		t.Fatalf("manifest: %v", err)
	}
	if !strings.HasPrefix(m.WSEndpoint, "wss://astravpn79.duckdns.org/ws/") {
		t.Fatalf("unexpected ws endpoint %q", m.WSEndpoint)
	}
	// The advertised path must be exactly the secret one, otherwise the door stays shut.
	secret := st.GetSettings().WSTunnelPath
	if !strings.HasSuffix(m.WSEndpoint, secret) {
		t.Fatalf("manifest ws path does not match the secret: %q vs %q", m.WSEndpoint, secret)
	}
	// A port in the request host must not leak into the endpoint (front door is plain 443).
	m2, err := st.BuildClientManifestForRequestHost(peer.SubscriptionToken, "astravpn79.duckdns.org:8443", true)
	if err != nil {
		t.Fatalf("manifest with port: %v", err)
	}
	if strings.Contains(strings.TrimPrefix(m2.WSEndpoint, "wss://"), ":8443") {
		t.Fatalf("port leaked into ws endpoint: %q", m2.WSEndpoint)
	}
}
