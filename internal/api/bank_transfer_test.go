package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

func openBankTransferAPITestStore(t *testing.T) *store.Store {
	t.Helper()
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

func apiBankTransferSettings() store.BankTransferSettings {
	return store.BankTransferSettings{
		Enabled:        true,
		Country:        "Testland",
		Currency:       "EUR",
		BankName:       "Example Bank",
		Recipient:      "AstraVPN Test Recipient",
		AccountDetails: "TEST-ACCOUNT-123",
		Prices: map[string]float64{
			"pro_30d":  12.5,
			"pro_90d":  30,
			"pro_365d": 100,
		},
	}
}

func apiRequest(handler http.Handler, method, path string, body any) *httptest.ResponseRecorder {
	var raw []byte
	if body != nil {
		raw, _ = json.Marshal(body)
	}
	req := httptest.NewRequest(method, path, bytes.NewReader(raw))
	res := httptest.NewRecorder()
	handler.ServeHTTP(res, req)
	return res
}

func TestBankTransferSubmissionGrantsAccessPendingReview(t *testing.T) {
	st := openBankTransferAPITestStore(t)
	if err := st.UpdateBankTransferSettings(apiBankTransferSettings()); err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, true).Handler()
	create := apiRequest(handler, http.MethodPost, "/api/billing/v1/orders", map[string]any{
		"telegram_user_id": 81001,
		"username":         "buyer",
		"display_name":     "Buyer",
		"plan_id":          "pro_30d",
		"provider":         "bank_transfer",
	})
	if create.Code != http.StatusCreated {
		t.Fatalf("create bank-transfer order returned %d: %s", create.Code, create.Body.String())
	}
	var created struct {
		Order store.PaymentOrder `json:"order"`
		URL   string             `json:"webhook_url"`
	}
	if err := json.Unmarshal(create.Body.Bytes(), &created); err != nil {
		t.Fatal(err)
	}
	if created.Order.BankTransfer == nil || created.Order.BankTransfer.BankName != "Example Bank" || created.URL != "" {
		t.Fatalf("bank-transfer order response did not contain only its configured details: %+v", created)
	}

	wrongOwner := apiRequest(handler, http.MethodPost, "/api/billing/v1/orders/"+created.Order.ID+"/transfer-submitted", map[string]any{
		"telegram_user_id": 99999,
	})
	if wrongOwner.Code != http.StatusForbidden {
		t.Fatalf("wrong Telegram owner report returned %d, want 403: %s", wrongOwner.Code, wrongOwner.Body.String())
	}

	report := apiRequest(handler, http.MethodPost, "/api/billing/v1/orders/"+created.Order.ID+"/transfer-submitted", map[string]any{
		"telegram_user_id": 81001,
	})
	if report.Code != http.StatusOK {
		t.Fatalf("report transfer returned %d: %s", report.Code, report.Body.String())
	}
	var reported struct {
		Order store.PaymentOrder `json:"order"`
	}
	if err := json.Unmarshal(report.Body.Bytes(), &reported); err != nil {
		t.Fatal(err)
	}
	if reported.Order.Status != "awaiting_review" || reported.Order.TransferReportedAt == nil {
		t.Fatalf("report did not enter review state: %+v", reported.Order)
	}
	peer, err := st.GetPeer(created.Order.PeerID)
	if err != nil || !peer.Enabled || peer.ExpiresAt == nil {
		t.Fatalf("user report did not grant access: peer=%+v err=%v", peer, err)
	}
	expiry := *peer.ExpiresAt

	// Bank transfers are not eligible for the automatic webhook path.
	webhook := apiRequest(handler, http.MethodPost, "/api/billing/v1/webhook/bank_transfer", map[string]any{"order_id": created.Order.ID})
	if webhook.Code != http.StatusNotFound {
		t.Fatalf("bank-transfer webhook returned %d, want 404: %s", webhook.Code, webhook.Body.String())
	}
	unchanged, err := st.GetPaymentOrder(created.Order.ID)
	if err != nil || unchanged.Status != "awaiting_review" {
		t.Fatalf("webhook changed review order: order=%+v err=%v", unchanged, err)
	}

	approvalPath := "/api/orders/" + created.Order.ID + "/bank-transfer/approve"
	if res := apiRequest(handler, http.MethodPost, approvalPath, nil); res.Code != http.StatusForbidden {
		t.Fatalf("approval with authentication disabled returned %d, want 403", res.Code)
	}
	adminServer := NewServer(st, nil, false)
	adminServer.tokens["test-session"] = time.Now().Add(time.Hour)
	adminRequest := httptest.NewRequest(http.MethodPost, approvalPath, nil)
	adminRequest.Header.Set("Authorization", "Bearer test-session")
	approved := httptest.NewRecorder()
	adminServer.Handler().ServeHTTP(approved, adminRequest)
	if approved.Code != http.StatusOK {
		t.Fatalf("admin approval returned %d: %s", approved.Code, approved.Body.String())
	}
	paid, err := st.GetPaymentOrder(created.Order.ID)
	if err != nil || paid.Status != "paid" {
		t.Fatalf("admin approval did not mark order paid: order=%+v err=%v", paid, err)
	}
	peer, err = st.GetPeer(created.Order.PeerID)
	if err != nil || !peer.Enabled || peer.ExpiresAt == nil || !peer.ExpiresAt.Equal(expiry) {
		t.Fatalf("admin approval changed granted access: peer=%+v err=%v", peer, err)
	}
}

func TestBankTransferReportChecksTelegramOwnerAndAdminApprovalRequiresAuth(t *testing.T) {
	st := openBankTransferAPITestStore(t)
	if err := st.UpdateBankTransferSettings(apiBankTransferSettings()); err != nil {
		t.Fatal(err)
	}
	order, err := st.CreatePaymentOrder(81002, "buyer", "Buyer", "pro_30d", "bank_transfer")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := st.ReportBankTransferPayment(order.ID, 81002); err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, false).Handler()

	wrongOwner := apiRequest(handler, http.MethodPost, "/api/billing/v1/orders/"+order.ID+"/transfer-submitted", map[string]any{
		"telegram_user_id": 99999,
	})
	// Requests are protected by the bot/admin token before reaching the ownership check.
	if wrongOwner.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated transfer report returned %d, want 401", wrongOwner.Code)
	}
	unauthorizedApproval := apiRequest(handler, http.MethodPost, "/api/orders/"+order.ID+"/bank-transfer/approve", nil)
	if unauthorizedApproval.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated approval returned %d, want 401", unauthorizedApproval.Code)
	}
	stillReview, err := st.GetPaymentOrder(order.ID)
	if err != nil || stillReview.Status != "awaiting_review" {
		t.Fatalf("unauthenticated API call changed order: order=%+v err=%v", stillReview, err)
	}
}
