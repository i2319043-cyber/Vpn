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
	"path/filepath"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

const cryptoPayTestToken = "test-crypto-pay-api-token"

func openCryptoPayTestStore(t *testing.T) *store.Store {
	t.Helper()
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

func newCryptoPayTestHandler(t *testing.T, st *store.Store, disableAuth bool) http.Handler {
	t.Helper()
	t.Setenv("CRYPTO_PAY_API_TOKEN", cryptoPayTestToken)
	return NewServer(st, nil, disableAuth).Handler()
}

func cryptoPayTestEvent(t *testing.T, orderID, updateType, status, currencyType, asset, amount string) []byte {
	t.Helper()
	update := map[string]any{
		"update_id":    123,
		"update_type":  updateType,
		"request_date": "2026-12-01T12:00:00Z",
		"payload": map[string]any{
			"invoice_id":    880055535,
			"currency_type": currencyType,
			"asset":         asset,
			"amount":        amount,
			"status":        status,
			"payload":       orderID,
		},
	}
	body, err := json.Marshal(update)
	if err != nil {
		t.Fatalf("marshal Crypto Pay update: %v", err)
	}
	return body
}

func signCryptoPayTestBody(token string, body []byte) string {
	secret := sha256.Sum256([]byte(token))
	mac := hmac.New(sha256.New, secret[:])
	_, _ = mac.Write(body)
	return hex.EncodeToString(mac.Sum(nil))
}

func postCryptoPayWebhook(handler http.Handler, body []byte, signature string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/cryptobot", bytes.NewReader(body))
	if signature != "" {
		req.Header.Set("Crypto-Pay-API-Signature", signature)
	}
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	return res
}

func TestCryptoPayWebhookSignatureUsesHashedAPITokenAndRawBody(t *testing.T) {
	body := []byte(`{"update_id":1}`)
	const signature = "dfd8e5cc5d878b6a76156358dc6ca5139d30c0447daa3d9556945e6d802411a0"
	if !verifyCryptoPayWebhookSignature(cryptoPayTestToken, body, signature) {
		t.Fatal("official Crypto Pay HMAC construction did not verify the known signature")
	}
	if verifyCryptoPayWebhookSignature("wrong-token", body, signature) {
		t.Fatal("signature verified with the wrong Crypto Pay API token")
	}
	if verifyCryptoPayWebhookSignature(cryptoPayTestToken, append(body, ' '), signature) {
		t.Fatal("signature verified after the raw request body changed")
	}
}

func TestCryptoPayWebhookAuthenticatesAndIsIdempotent(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990001, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatalf("create Crypto Pay order: %v", err)
	}
	handler := newCryptoPayTestHandler(t, st, false)
	body := cryptoPayTestEvent(t, order.ID, "invoice_paid", "paid", "crypto", "USDT", "2.20")
	signature := signCryptoPayTestBody(cryptoPayTestToken, body)

	first := postCryptoPayWebhook(handler, body, signature)
	if first.Code != http.StatusOK {
		t.Fatalf("first delivery returned %d: %s", first.Code, first.Body.String())
	}
	paidOrder, err := st.GetPaymentOrder(order.ID)
	if err != nil || paidOrder.Status != "paid" {
		t.Fatalf("order after first delivery = %+v, err=%v", paidOrder, err)
	}
	peerAfterFirst, err := st.GetPeer(order.PeerID)
	if err != nil || peerAfterFirst.ExpiresAt == nil {
		t.Fatalf("subscription was not activated: peer=%+v err=%v", peerAfterFirst, err)
	}
	firstExpiry := *peerAfterFirst.ExpiresAt

	second := postCryptoPayWebhook(handler, body, signature)
	if second.Code != http.StatusOK {
		t.Fatalf("duplicate delivery returned %d: %s", second.Code, second.Body.String())
	}
	peerAfterSecond, err := st.GetPeer(order.PeerID)
	if err != nil || peerAfterSecond.ExpiresAt == nil || !peerAfterSecond.ExpiresAt.Equal(firstExpiry) {
		t.Fatalf("duplicate delivery extended the subscription again: first=%v second=%v err=%v", firstExpiry, peerAfterSecond.ExpiresAt, err)
	}
}

func TestCryptoPayWebhookRejectsInvalidSignatureEvenWhenAuthIsDisabled(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990002, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	handler := newCryptoPayTestHandler(t, st, true)
	body := cryptoPayTestEvent(t, order.ID, "invoice_paid", "paid", "crypto", "USDT", "2.20")

	res := postCryptoPayWebhook(handler, body, "")
	if res.Code != http.StatusUnauthorized {
		t.Fatalf("unsigned webhook returned %d, want 401: %s", res.Code, res.Body.String())
	}
	unchanged, err := st.GetPaymentOrder(order.ID)
	if err != nil || unchanged.Status != "pending" {
		t.Fatalf("unsigned webhook changed order: %+v err=%v", unchanged, err)
	}
}

func TestCryptoPayOrderCreationRequiresConfiguredWebhookToken(t *testing.T) {
	st := openCryptoPayTestStore(t)
	t.Setenv("CRYPTO_PAY_API_TOKEN", "")
	handler := NewServer(st, nil, true).Handler()
	body := []byte(`{"telegram_user_id":990008,"username":"buyer","display_name":"Buyer","plan_id":"pro_30d","provider":"cryptobot"}`)
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/orders", bytes.NewReader(body))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusServiceUnavailable {
		t.Fatalf("Crypto Pay order creation returned %d, want 503: %s", res.Code, res.Body.String())
	}
	orders, _ := st.ListOrders()
	if len(orders) != 0 {
		t.Fatalf("order was persisted without webhook verification configuration: %+v", orders)
	}
}

func TestCryptoPayWebhookFailsClosedWithoutConfiguredToken(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990003, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	t.Setenv("CRYPTO_PAY_API_TOKEN", "")
	handler := NewServer(st, nil, false).Handler()
	body := cryptoPayTestEvent(t, order.ID, "invoice_paid", "paid", "crypto", "USDT", "2.20")

	res := postCryptoPayWebhook(handler, body, signCryptoPayTestBody(cryptoPayTestToken, body))
	if res.Code != http.StatusServiceUnavailable {
		t.Fatalf("unconfigured webhook returned %d, want 503: %s", res.Code, res.Body.String())
	}
}

func TestCryptoPayWebhookRejectsNonPaidOrMismatchedInvoices(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990004, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	handler := newCryptoPayTestHandler(t, st, false)

	cases := []struct {
		name         string
		updateType   string
		status       string
		currencyType string
		asset        string
		amount       string
	}{
		{"wrong update type", "invoice_created", "paid", "crypto", "USDT", "2.20"},
		{"not paid", "invoice_paid", "active", "crypto", "USDT", "2.20"},
		{"fiat-denominated invoice", "invoice_paid", "paid", "fiat", "USDT", "2.20"},
		{"wrong crypto asset", "invoice_paid", "paid", "crypto", "TON", "2.20"},
		{"underpayment", "invoice_paid", "paid", "crypto", "USDT", "2.19"},
		{"overpayment mismatch", "invoice_paid", "paid", "crypto", "USDT", "2.21"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body := cryptoPayTestEvent(t, order.ID, tc.updateType, tc.status, tc.currencyType, tc.asset, tc.amount)
			res := postCryptoPayWebhook(handler, body, signCryptoPayTestBody(cryptoPayTestToken, body))
			if res.Code == http.StatusOK {
				t.Fatalf("invalid invoice was accepted: %s", res.Body.String())
			}
			unchanged, err := st.GetPaymentOrder(order.ID)
			if err != nil || unchanged.Status != "pending" {
				t.Fatalf("invalid event changed order: %+v err=%v", unchanged, err)
			}
		})
	}
}

func TestCryptoPayWebhookRejectsMismatchedPaidAmountWhenProvided(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990009, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	handler := newCryptoPayTestHandler(t, st, false)
	body := cryptoPayTestEvent(t, order.ID, "invoice_paid", "paid", "crypto", "USDT", "2.20")
	var update map[string]any
	if err := json.Unmarshal(body, &update); err != nil {
		t.Fatal(err)
	}
	invoice := update["payload"].(map[string]any)
	invoice["paid_asset"] = "USDT"
	invoice["paid_amount"] = "2.19"
	body, err = json.Marshal(update)
	if err != nil {
		t.Fatal(err)
	}

	res := postCryptoPayWebhook(handler, body, signCryptoPayTestBody(cryptoPayTestToken, body))
	if res.Code == http.StatusOK {
		t.Fatalf("mismatched paid_amount was accepted: %s", res.Body.String())
	}
	unchanged, err := st.GetPaymentOrder(order.ID)
	if err != nil || unchanged.Status != "pending" {
		t.Fatalf("mismatched paid_amount changed order: %+v err=%v", unchanged, err)
	}
}

func TestCryptoPayWebhookChecksProviderAndCanceledStatus(t *testing.T) {
	st := openCryptoPayTestStore(t)
	wrongProviderOrder, err := st.CreatePaymentOrder(990005, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	canceledOrder, err := st.CreatePaymentOrder(990006, "buyer2", "Buyer 2", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.CancelPaymentOrder(canceledOrder.ID); err != nil {
		t.Fatalf("cancel order: %v", err)
	}
	handler := newCryptoPayTestHandler(t, st, false)

	for _, tc := range []struct {
		name    string
		orderID string
	}{
		{"other provider", wrongProviderOrder.ID},
		{"canceled order", canceledOrder.ID},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body := cryptoPayTestEvent(t, tc.orderID, "invoice_paid", "paid", "crypto", "USDT", "2.20")
			res := postCryptoPayWebhook(handler, body, signCryptoPayTestBody(cryptoPayTestToken, body))
			if res.Code == http.StatusOK {
				t.Fatalf("webhook unexpectedly accepted order %s", tc.orderID)
			}
		})
	}
	if got, _ := st.GetPaymentOrder(wrongProviderOrder.ID); got.Status != "pending" {
		t.Fatalf("foreign provider order was changed: %+v", got)
	}
	if got, _ := st.GetPaymentOrder(canceledOrder.ID); got.Status != "canceled" {
		t.Fatalf("canceled order was changed: %+v", got)
	}
}

func TestGenericWebhookCannotCompleteCryptoPayOrder(t *testing.T) {
	st := openCryptoPayTestStore(t)
	order, err := st.CreatePaymentOrder(990007, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, false).Handler()
	body := []byte(fmt.Sprintf(`{"event":"payment.succeeded","object":{"status":"succeeded","amount":{"value":"%.2f","currency":%q},"metadata":{"order_id":%q}}}`, order.Amount, order.Currency, order.ID))
	mac := hmac.New(sha256.New, []byte(st.GetSettings().WebhookSecret))
	_, _ = mac.Write(body)
	req := httptest.NewRequest(http.MethodPost, "/api/billing/v1/webhook/yookassa", bytes.NewReader(body))
	req.Header.Set("X-Webhook-Signature", hex.EncodeToString(mac.Sum(nil)))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	if res.Code != http.StatusConflict {
		t.Fatalf("cross-provider webhook returned %d, want 409: %s", res.Code, res.Body.String())
	}
	unchanged, err := st.GetPaymentOrder(order.ID)
	if err != nil || unchanged.Status != "pending" {
		t.Fatalf("cross-provider webhook changed order: %+v err=%v", unchanged, err)
	}
}

func TestCryptoPayTokenIsNotReturnedBySettingsOrBackupAPI(t *testing.T) {
	st := openCryptoPayTestStore(t)
	t.Setenv("CRYPTO_PAY_API_TOKEN", cryptoPayTestToken)
	handler := NewServer(st, nil, true).Handler()
	for _, target := range []string{"/api/settings", "/api/backup/export"} {
		req := httptest.NewRequest(http.MethodGet, target, nil)
		res := httptest.NewRecorder()
		handler.ServeHTTP(res, req)
		if res.Code != http.StatusOK {
			t.Fatalf("GET %s returned %d: %s", target, res.Code, res.Body.String())
		}
		if bytes.Contains(res.Body.Bytes(), []byte(cryptoPayTestToken)) {
			t.Fatalf("GET %s exposed the Crypto Pay API token", target)
		}
	}
}
