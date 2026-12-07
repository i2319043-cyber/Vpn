package store

import (
	"path/filepath"
	"strings"
	"testing"
)

// Switching a node to a ws:// demo bridge must not erase the real host:8443 TLS endpoint:
// losing it silently disables the TLS rung for every client.
func TestSettingsKeepDirectTLSEndpointAcrossDemoWS(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer st.Close()

	if _, err := st.UpdateSettings("SE", "vpn.example.com:51820", nil, 0, true, "", "vpn.example.com:8443"); err != nil {
		t.Fatalf("set direct: %v", err)
	}
	// Demo stand turns the node into a WebSocket bridge.
	if _, err := st.UpdateSettings("SE", "", nil, 0, true, "", "ws://demo.example.com:8081"); err != nil {
		t.Fatalf("set ws: %v", err)
	}
	if got := st.GetSettings().PublicTLSEndpoint; !strings.HasPrefix(got, "ws://") {
		t.Fatalf("expected ws bridge while demo is active, got %q", got)
	}
	if got := st.GetSettings().DirectTLSEndpoint; got != "vpn.example.com:8443" {
		t.Fatalf("direct TLS endpoint lost: %q", got)
	}
	// Demo ends: the real TLS endpoint must come back by itself.
	if _, err := st.UpdateSettings("SE", "", nil, 0, true, "", ""); err != nil {
		t.Fatalf("clear: %v", err)
	}
	if got := st.GetSettings().PublicTLSEndpoint; got != "vpn.example.com:8443" {
		t.Fatalf("direct TLS endpoint not restored, got %q", got)
	}
}
