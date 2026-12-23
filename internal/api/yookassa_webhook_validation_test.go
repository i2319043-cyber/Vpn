package api

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

const (
	yooTestPaymentID = "pay-test-001"
	yooTestShopID    = "test-shop"
	yooTestSecret    = "test-secret"
)

func TestYooKassaWebhookVerifiesPaymentWithProviderAPI(t *testing.T) {
	t.Setenv("YOOKASSA_SHOP_ID", "")
	t.Setenv("YOOKASSA_SECRET_KEY", "")
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(991001, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}

	apiPayment := yooPaymentJSON(yooTestPaymentID, "succeeded", true, fmt.Sprintf("%.2f", order.Amount), order.Currency, order.ID)
	server, apiCalls := makeYooKassaTestAPI(t, apiPayment)
	handler := newYooKassaConfiguredHandler(t, st, server)

	// The notification's status/amount are deliberately false. They must not matter: only the
	// authenticated GET /v3/payments/{id} response is authoritative.
	body := []byte(`{"event":"payment.succeeded","object":{"id":"pay-test-001","status":"pending","paid":false,"amount":{"value":"0.01","currency":"USD"}}}`)
	res := postYooKassaNotification(handler, body)
	if res.Code != http.StatusOK {
		t.Fatalf("valid provider-confirmed payment returned %d: %s", res.Code, res.Body.String())
	}
	if got := apiCalls.Load(); got != 1 {
		t.Fatalf("YooKassa API called %d times, want 1", got)
	}
	paid, err := st.GetPaymentOrder(order.ID)
	if err != nil || paid.Status != "paid" {
		t.Fatalf("order not marked paid after provider confirmation: %+v err=%v", paid, err)
	}

	// YooKassa can retry a notification; completion remains idempotent.
	res = postYooKassaNotification(handler, body)
	if res.Code != http.StatusOK {
		t.Fatalf("duplicate provider-confirmed payment returned %d: %s", res.Code, res.Body.String())
	}
	if got := apiCalls.Load(); got != 2 {
		t.Fatalf("duplicate notification made %d API calls total, want 2", got)
	}
}

func TestYooKassaWebhookRejectsUnconfirmedNotifications(t *testing.T) {
	cases := []struct {
		name       string
		event      string
		status     string
		paid       bool
		value      string
		currency   string
		metadataID string
		wantStatus int
		wantCalls  int32
	}{
		{"wrong event", "payment.waiting_for_capture", "succeeded", true, "$ORDER_AMOUNT", "$ORDER_CURRENCY", "", http.StatusUnprocessableEntity, 0},
		{"pending API payment", "payment.succeeded", "pending", false, "$ORDER_AMOUNT", "$ORDER_CURRENCY", "", http.StatusServiceUnavailable, 1},
		{"wrong amount", "payment.succeeded", "succeeded", true, "$WRONG_AMOUNT", "$ORDER_CURRENCY", "", http.StatusUnprocessableEntity, 1},
		{"wrong currency", "payment.succeeded", "succeeded", true, "$ORDER_AMOUNT", "$WRONG_CURRENCY", "", http.StatusUnprocessableEntity, 1},
		{"foreign metadata order", "payment.succeeded", "succeeded", true, "$ORDER_AMOUNT", "$ORDER_CURRENCY", "unknown-order", http.StatusNotFound, 1},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("YOOKASSA_SHOP_ID", "")
			t.Setenv("YOOKASSA_SECRET_KEY", "")
			st := openCryptoPayTestStore(t)
			order, err := st.CreatePaymentOrder(991002, "buyer", "Buyer", "pro_30d", "yookassa")
			if err != nil {
				t.Fatal(err)
			}
			metadataOrderID := tc.metadataID
			if metadataOrderID == "" {
				metadataOrderID = order.ID
			}
			amount, currency := tc.value, tc.currency
			switch amount {
			case "$ORDER_AMOUNT":
				amount = fmt.Sprintf("%.2f", order.Amount)
			case "$WRONG_AMOUNT":
				amount = fmt.Sprintf("%.2f", order.Amount+1)
			}
			switch currency {
			case "$ORDER_CURRENCY":
				currency = order.Currency
			case "$WRONG_CURRENCY":
				currency = "USD"
				if currency == order.Currency {
					currency = "EUR"
				}
			}
			apiPayment := yooPaymentJSON(yooTestPaymentID, tc.status, tc.paid, amount, currency, metadataOrderID)
			server, apiCalls := makeYooKassaTestAPI(t, apiPayment)
			handler := newYooKassaConfiguredHandler(t, st, server)
			body, _ := json.Marshal(map[string]any{
				"event":  tc.event,
				"object": map[string]any{"id": yooTestPaymentID},
			})
			res := postYooKassaNotification(handler, body)
			if res.Code != tc.wantStatus {
				t.Fatalf("notification returned %d, want %d: %s", res.Code, tc.wantStatus, res.Body.String())
			}
			if got := apiCalls.Load(); got != tc.wantCalls {
				t.Fatalf("YooKassa API called %d times, want %d", got, tc.wantCalls)
			}
			unchanged, err := st.GetPaymentOrder(order.ID)
			if err != nil || unchanged.Status != "pending" {
				t.Fatalf("invalid notification changed order: %+v err=%v", unchanged, err)
			}
		})
	}
}

func TestYooKassaOrderCreationRequiresProviderCredentials(t *testing.T) {
	t.Setenv("YOOKASSA_SHOP_ID", "")
	t.Setenv("YOOKASSA_SECRET_KEY", "")
	st := openCryptoPayTestStore(t)
	handler := NewServer(st, nil, true).Handler()
	body := []byte(`{"telegram_user_id":991004,"username":"buyer","display_name":"Buyer","plan_id":"pro_30d","provider":"yookassa"}`)
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/orders", bytes.NewReader(body))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusServiceUnavailable {
		t.Fatalf("order creation without YooKassa credentials returned %d, want 503: %s", res.Code, res.Body.String())
	}
	orders, _ := st.ListOrders()
	if len(orders) != 0 {
		t.Fatalf("order persisted without YooKassa credentials: %+v", orders)
	}
}

func TestYooKassaWebhookFailsClosedWithoutCredentials(t *testing.T) {
	t.Setenv("YOOKASSA_SHOP_ID", "")
	t.Setenv("YOOKASSA_SECRET_KEY", "")
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(991003, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, false).Handler()
	body := []byte(fmt.Sprintf(
		`{"event":"payment.succeeded","object":{"id":%q,"status":"succeeded","amount":{"value":"%.2f","currency":%q},"metadata":{"order_id":%q}}}`,
		yooTestPaymentID, order.Amount, order.Currency, order.ID,
	))
	mac := hmac.New(sha256.New, []byte(st.GetSettings().WebhookSecret))
	_, _ = mac.Write(body)
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/yookassa", bytes.NewReader(body))
	req.Header.Set("X-Webhook-Signature", hex.EncodeToString(mac.Sum(nil)))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusServiceUnavailable {
		t.Fatalf("webhook without provider credentials returned %d, want 503: %s", res.Code, res.Body.String())
	}
	unchanged, err := st.GetPaymentOrder(order.ID)
	if err != nil || unchanged.Status != "pending" {
		t.Fatalf("unverified notification changed order: %+v err=%v", unchanged, err)
	}
}

func makeYooKassaTestAPI(t *testing.T, apiResponse string) (*httptest.Server, *atomic.Int32) {
	t.Helper()
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Method != http.MethodGet || r.URL.Path != "/v3/payments/"+yooTestPaymentID {
			http.Error(w, "unexpected request", http.StatusNotFound)
			return
		}
		user, pass, ok := r.BasicAuth()
		if !ok || user != yooTestShopID || pass != yooTestSecret {
			http.Error(w, "bad Basic Auth", http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(apiResponse))
	}))
	t.Cleanup(server.Close)
	return server, &calls
}

func newYooKassaConfiguredHandler(t *testing.T, st *store.Store, apiServer *httptest.Server) http.Handler {
	t.Helper()
	server := NewServer(st, nil, false)
	server.yookassaShopID = yooTestShopID
	server.yookassaSecret = yooTestSecret
	server.yookassaAPIBaseURL = apiServer.URL + "/v3"
	server.yookassaHTTPClient = apiServer.Client()
	return server.Handler()
}

func postYooKassaNotification(handler http.Handler, body []byte) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/yookassa", bytes.NewReader(body))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	return res
}

func yooPaymentJSON(id, status string, paid bool, value, currency, orderID string) string {
	body, _ := json.Marshal(map[string]any{
		"id":     id,
		"status": status,
		"paid":   paid,
		"amount": map[string]string{"value": value, "currency": currency},
		"metadata": map[string]string{
			"order_id": orderID,
		},
	})
	return string(body)
}
