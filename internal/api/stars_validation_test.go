package api

import (
	"net/http"
	"testing"
	"time"
)

func TestStarsValidationRejectsInvalidAndUnauthenticatedRequests(t *testing.T) {
	st := openBankTransferAPITestStore(t)
	ord, err := st.CreatePaymentOrder(123, "test", "test", "pro_30d", "tg_stars")
	if err != nil {
		t.Fatal(err)
	}
	other, err := st.CreatePaymentOrder(123, "test", "test", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	server := NewServer(st, nil, false)
	server.tokens["session"] = time.Now().Add(time.Hour)
	handler := server.Handler()
	body := map[string]any{"order_id": ord.ID, "telegram_user_id": 123, "currency": "XTR", "total_amount": ord.Amount, "external_id": "charge"}
	for _, path := range []string{"/api/billing/v1/stars/pre-checkout", "/api/billing/v1/webhook/tg_stars"} {
		res := apiRequest(handler, http.MethodPost, path, body)
		if res.Code != http.StatusUnauthorized {
			t.Fatalf("%s unauthenticated: %d", path, res.Code)
		}
	}
	// With auth disabled in this isolated handler, exercise all invalid order fields.
	handler = NewServer(st, nil, true).Handler()
	for name, replacement := range map[string]map[string]any{
		"missing":  {"order_id": "missing"},
		"provider": {"order_id": other.ID},
		"buyer":    {"telegram_user_id": 124},
		"amount":   {"total_amount": 1},
		"currency": {"currency": "USD"},
	} {
		bad := make(map[string]any)
		for k, v := range body {
			bad[k] = v
		}
		for k, v := range replacement {
			bad[k] = v
		}
		for _, path := range []string{"/api/billing/v1/stars/pre-checkout", "/api/billing/v1/webhook/tg_stars"} {
			if res := apiRequest(handler, http.MethodPost, path, bad); res.Code != http.StatusConflict && !(name == "missing" && res.Code == http.StatusNotFound) {
				t.Fatalf("%s %s: %d %s", name, path, res.Code, res.Body.String())
			}
		}
	}
	if _, err := st.CancelPaymentOrder(ord.ID); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"/api/billing/v1/stars/pre-checkout", "/api/billing/v1/webhook/tg_stars"} {
		if res := apiRequest(handler, http.MethodPost, path, body); res.Code != http.StatusConflict {
			t.Fatalf("canceled %s: %d", path, res.Code)
		}
	}
}
