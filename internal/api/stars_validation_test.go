package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path/filepath"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func postStarsTestJSON(handler http.Handler, path string, body any, token string) *httptest.ResponseRecorder {
	raw, _ := json.Marshal(body)
	req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	return res
}

func TestStarsValidationRejectsUnauthenticatedAndMismatchedPaymentDetails(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	order, err := st.CreatePaymentOrder(123, "buyer", "Buyer", "pro_30d", "tg_stars")
	if err != nil {
		t.Fatal(err)
	}
	otherProviderOrder, err := st.CreatePaymentOrder(123, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}

	settings := st.GetSettings()
	prefix, err := netip.ParsePrefix(settings.SubnetCIDR)
	if err != nil {
		t.Fatal(err)
	}
	vpnEngine, err := engine.NewServer(st, "127.0.0.1:0", tun.NewVirtualTUN("stars-test", prefix.Addr().As4(), settings.MTU, false), "test")
	if err != nil {
		t.Fatal(err)
	}
	defer vpnEngine.Close()

	server := NewServer(st, vpnEngine, false)
	server.tokens["trusted-session"] = time.Now().Add(time.Hour)
	handler := server.Handler()
	valid := starsPaymentDetails{
		OrderID: order.ID, TelegramUserID: 123, Currency: "XTR", TotalAmount: int64(order.Amount), ExternalID: "telegram-charge-id",
	}
	for _, path := range []string{"/api/billing/v1/stars/pre-checkout", "/api/billing/v1/webhook/tg_stars"} {
		if res := postStarsTestJSON(handler, path, valid, ""); res.Code != http.StatusUnauthorized {
			t.Fatalf("%s unauthenticated status=%d, want 401", path, res.Code)
		}
	}
	if res := postStarsTestJSON(handler, "/api/billing/v1/stars/pre-checkout", valid, "trusted-session"); res.Code != http.StatusOK {
		t.Fatalf("valid pre-checkout returned %d: %s", res.Code, res.Body.String())
	}

	authOffServer := NewServer(st, vpnEngine, true)
	authOffServer.tokens["trusted-session"] = time.Now().Add(time.Hour)
	authOffHandler := authOffServer.Handler()
	if res := postStarsTestJSON(authOffHandler, "/api/billing/v1/stars/pre-checkout", valid, ""); res.Code != http.StatusUnauthorized {
		t.Fatalf("auth-disabled pre-checkout without a real session returned %d, want 401", res.Code)
	}
	if res := postStarsTestJSON(authOffHandler, "/api/billing/v1/webhook/tg_stars", valid, ""); res.Code != http.StatusUnauthorized {
		t.Fatalf("auth-disabled Stars callback without a real session returned %d, want 401", res.Code)
	}
	invalidCases := []struct {
		name   string
		change func(*starsPaymentDetails)
	}{
		{"unknown order", func(d *starsPaymentDetails) { d.OrderID = "missing-order" }},
		{"wrong provider", func(d *starsPaymentDetails) { d.OrderID = otherProviderOrder.ID }},
		{"wrong buyer", func(d *starsPaymentDetails) { d.TelegramUserID++ }},
		{"wrong currency", func(d *starsPaymentDetails) { d.Currency = "USD" }},
		{"wrong amount", func(d *starsPaymentDetails) { d.TotalAmount++ }},
	}
	for _, tc := range invalidCases {
		t.Run(tc.name, func(t *testing.T) {
			bad := valid
			tc.change(&bad)
			if res := postStarsTestJSON(authOffHandler, "/api/billing/v1/stars/pre-checkout", bad, "trusted-session"); res.Code != http.StatusConflict {
				t.Fatalf("pre-checkout status=%d, want 409: %s", res.Code, res.Body.String())
			}
			webhook := postStarsTestJSON(authOffHandler, "/api/billing/v1/webhook/tg_stars", bad, "trusted-session")
			wantWebhookStatus := http.StatusConflict
			if tc.name == "unknown order" {
				wantWebhookStatus = http.StatusNotFound
			}
			if webhook.Code != wantWebhookStatus {
				t.Fatalf("webhook status=%d, want %d: %s", webhook.Code, wantWebhookStatus, webhook.Body.String())
			}
		})
	}

	paid := postStarsTestJSON(authOffHandler, "/api/billing/v1/webhook/tg_stars", valid, "trusted-session")
	if paid.Code != http.StatusOK {
		t.Fatalf("valid payment callback returned %d: %s", paid.Code, paid.Body.String())
	}
	updated, err := st.GetPaymentOrder(order.ID)
	if err != nil || updated.Status != "paid" {
		t.Fatalf("order after valid callback=%+v err=%v", updated, err)
	}
}
