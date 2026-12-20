package api

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"

)

func TestYooKassaWebhookRequiresPaidEventAndExactOrderAmount(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(991001, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, false).Handler()
	unsigned := []byte(fmt.Sprintf(
		`{"event":"payment.succeeded","object":{"status":"succeeded","amount":{"value":"%.2f","currency":%q},"metadata":{"order_id":%q}}}`,
		order.Amount, order.Currency, order.ID,
	))
	for name, testHandler := range map[string]http.Handler{
		"auth enabled":  handler,
		"auth disabled": NewServer(st, nil, true).Handler(),
	} {
		req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/yookassa", bytes.NewReader(unsigned))
		res := httptest.NewRecorder()
		testHandler.ServeHTTP(res, req)
		if res.Code != http.StatusUnauthorized {
			t.Errorf("%s accepted unsigned webhook with HTTP %d", name, res.Code)
		}
	}

	cases := []struct {
		name   string
		event  string
		status string
		value  string
		ccy    string
	}{
		{"wrong event", "payment.waiting_for_capture", "succeeded", fmt.Sprintf("%.2f", order.Amount), order.Currency},
		{"not paid", "payment.succeeded", "pending", fmt.Sprintf("%.2f", order.Amount), order.Currency},
		{"wrong amount", "payment.succeeded", "succeeded", "0.01", order.Currency},
		{"wrong currency", "payment.succeeded", "succeeded", fmt.Sprintf("%.2f", order.Amount), "USD"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body := []byte(fmt.Sprintf(
				`{"event":%q,"object":{"status":%q,"amount":{"value":%q,"currency":%q},"metadata":{"order_id":%q}}}`,
				tc.event, tc.status, tc.value, tc.ccy, order.ID,
			))
			mac := hmac.New(sha256.New, []byte(st.GetSettings().WebhookSecret))
			_, _ = mac.Write(body)
			req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/yookassa", bytes.NewReader(body))
			req.Header.Set("X-Webhook-Signature", hex.EncodeToString(mac.Sum(nil)))
			res := httptest.NewRecorder()
			handler.ServeHTTP(res, req)
			if res.Code == http.StatusOK {
				t.Fatalf("invalid signed payment event was accepted: %s", res.Body.String())
			}
			unchanged, err := st.GetPaymentOrder(order.ID)
			if err != nil || unchanged.Status != "pending" {
				t.Fatalf("invalid payment event changed order: %+v err=%v", unchanged, err)
			}
		})
	}

}
