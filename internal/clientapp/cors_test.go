package clientapp

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestClientDaemonRejectsCrossOriginBrowserRequests(t *testing.T) {
	called := false
	handler := withCORS(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusNoContent)
	}))

	req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:8081/api/app/connect", nil)
	req.Host = "127.0.0.1:8081"
	req.Header.Set("Origin", "https://attacker.example")
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusForbidden || called {
		t.Fatalf("cross-origin request status=%d handler_called=%v", res.Code, called)
	}
	if got := res.Header().Get("Access-Control-Allow-Origin"); got != "" {
		t.Fatalf("cross-origin response unexpectedly allows origin %q", got)
	}
}

func TestClientDaemonAllowsOnlyMatchingLoopbackOrigin(t *testing.T) {
	for _, tc := range []struct {
		name   string
		origin string
		host   string
		want   int
	}{
		{"matching IPv4 loopback", "http://127.0.0.1:8081", "127.0.0.1:8081", http.StatusNoContent},
		{"matching localhost", "http://localhost:8081", "localhost:8081", http.StatusNoContent},
		{"DNS rebinding host", "http://attacker.example:8081", "attacker.example:8081", http.StatusForbidden},
		{"mismatched loopback port", "http://localhost:8082", "localhost:8081", http.StatusForbidden},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(http.MethodOptions, "http://"+tc.host+"/api/app/connect", nil)
			req.Host = tc.host
			req.Header.Set("Origin", tc.origin)
			res := httptest.NewRecorder()
			withCORS(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(http.StatusNoContent)
			})).ServeHTTP(res, req)
			if res.Code != tc.want {
				t.Fatalf("status=%d, want %d", res.Code, tc.want)
			}
			if tc.want == http.StatusNoContent && res.Header().Get("Access-Control-Allow-Origin") != tc.origin {
				t.Fatalf("allowed origin header=%q, want %q", res.Header().Get("Access-Control-Allow-Origin"), tc.origin)
			}
		})
	}
}
