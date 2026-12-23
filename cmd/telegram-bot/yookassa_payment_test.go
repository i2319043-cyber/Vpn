package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestCreateYooKassaPaymentUsesCredentialsAndReturnsHTTPSCheckout(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/v3/payments" {
			http.Error(w, "unexpected request", http.StatusNotFound)
			return
		}
		shop, secret, ok := r.BasicAuth()
		if !ok || shop != "test-shop" || secret != "test-secret" {
			http.Error(w, "invalid Basic Auth", http.StatusUnauthorized)
			return
		}
		if got := r.Header.Get("Idempotence-Key"); got != "order-123" {
			http.Error(w, "missing idempotence key", http.StatusBadRequest)
			return
		}
		var body struct {
			Amount struct {
				Value    string `json:"value"`
				Currency string `json:"currency"`
			} `json:"amount"`
			Capture           bool `json:"capture"`
			PaymentMethodData struct {
				Type string `json:"type"`
			} `json:"payment_method_data"`
			Confirmation struct {
				Type      string `json:"type"`
				ReturnURL string `json:"return_url"`
			} `json:"confirmation"`
			Metadata struct {
				OrderID string `json:"order_id"`
			} `json:"metadata"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Errorf("decode request: %v", err)
		}
		if body.Amount.Value != "12.50" || body.Amount.Currency != "RUB" || !body.Capture ||
			body.PaymentMethodData.Type != "bank_card" || body.Confirmation.Type != "redirect" ||
			body.Confirmation.ReturnURL != "https://t.me/astravpn_test_bot" || body.Metadata.OrderID != "order-123" {
			t.Errorf("unexpected YooKassa payment request: %+v", body)
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusCreated)
		_, _ = io.WriteString(w, `{"id":"payment-123","status":"pending","confirmation":{"confirmation_url":"https://yookassa.ru/checkout/payments/payment-123"}}`)
	}))
	defer server.Close()

	bot := &BotService{
		yookassaShopID:     "test-shop",
		yookassaSecret:     "test-secret",
		yookassaAPIBaseURL: server.URL + "/v3",
		httpClient:         server.Client(),
		botUsername:        "astravpn_test_bot",
	}
	checkoutURL, err := bot.createYooKassaPayment("order-123", "1 month", 12.5)
	if err != nil {
		t.Fatalf("createYooKassaPayment: %v", err)
	}
	if checkoutURL != "https://yookassa.ru/checkout/payments/payment-123" {
		t.Fatalf("checkout URL = %q", checkoutURL)
	}
}

func TestCreateYooKassaPaymentRejectsBadResponses(t *testing.T) {
	for _, tc := range []struct {
		name       string
		statusCode int
		body       string
	}{
		{"provider error", http.StatusBadRequest, `{"type":"error"}`},
		{"missing checkout", http.StatusCreated, `{"id":"payment-123","status":"pending"}`},
		{"non-HTTPS checkout", http.StatusCreated, `{"id":"payment-123","status":"pending","confirmation":{"confirmation_url":"http://example.test/pay"}}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.statusCode)
				_, _ = io.WriteString(w, tc.body)
			}))
			defer server.Close()
			bot := &BotService{
				yookassaShopID:     "test-shop",
				yookassaSecret:     "test-secret",
				yookassaAPIBaseURL: server.URL,
				httpClient:         server.Client(),
			}
			if _, err := bot.createYooKassaPayment("order-123", "1 month", 12.5); err == nil {
				t.Fatal("expected unusable YooKassa response to fail")
			}
		})
	}
}

func TestCreateYooKassaPaymentRequiresCredentials(t *testing.T) {
	bot := &BotService{yookassaShopID: "test-shop"}
	if _, err := bot.createYooKassaPayment("order-123", "1 month", 12.5); err == nil || !strings.Contains(err.Error(), "credentials") {
		t.Fatalf("missing credentials error = %v", err)
	}
}
