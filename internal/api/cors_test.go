package api

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestControlPlaneRejectsUnconfiguredCrossOriginRequests(t *testing.T) {
	called := false
	handler := withPermissivePreviewHeaders(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusNoContent)
	}))
	req := httptest.NewRequest(http.MethodPost, "https://vpn.example.test/api/peers", nil)
	req.Host = "vpn.example.test"
	req.Header.Set("Origin", "https://attacker.example")
	req.Header.Set("X-Forwarded-Proto", "https")
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusForbidden || called {
		t.Fatalf("cross-origin request status=%d handler_called=%v", res.Code, called)
	}
	if got := res.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("cross-origin response unexpectedly allows origin %q", got)
	}
}

func TestControlPlaneAllowsSameOriginAndExplicitOrigins(t *testing.T) {
	t.Setenv("ASTRAVPN_ALLOWED_ORIGINS", "https://operator.example")
	for _, tc := range []struct {
		origin string
		want   int
	}{
		{"https://vpn.example.test", http.StatusNoContent},
		{"https://operator.example", http.StatusNoContent},
		{"null", http.StatusForbidden},
		{"https://other.example", http.StatusForbidden},
	} {
		req := httptest.NewRequest(http.MethodOptions, "https://vpn.example.test/api/peers", nil)
		req.Host = "vpn.example.test"
		req.Header.Set("Origin", tc.origin)
		req.Header.Set("X-Forwarded-Proto", "https")
		res := httptest.NewRecorder()
		withPermissivePreviewHeaders(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusNoContent)
		})).ServeHTTP(res, req)
		if res.Code != tc.want {
			t.Errorf("origin %q status=%d, want %d", tc.origin, res.Code, tc.want)
		}
	}
}
