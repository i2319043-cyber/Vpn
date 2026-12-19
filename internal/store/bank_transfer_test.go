package store

import (
	"errors"
	"path/filepath"
	"testing"
)

func configuredBankTransfer() BankTransferSettings {
	return BankTransferSettings{
		Enabled:        true,
		Country:        "Testland",
		Currency:       "EUR",
		BankName:       "Example Bank",
		Recipient:      "AstraVPN Test Recipient",
		AccountDetails: "TEST-ACCOUNT-123",
		Instructions:   "Use the order ID as the payment reference.",
		QRPayload:      "test-bank-qr-payload",
		Prices: map[string]float64{
			"pro_30d":  12.50,
			"pro_90d":  30,
			"pro_365d": 100,
		},
	}
}

func openBankTransferStore(t *testing.T) (*Store, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "state.json")
	st, err := Open(path, "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st, path
}

func TestBankTransferOrderRequiresExplicitConfiguration(t *testing.T) {
	st, _ := openBankTransferStore(t)
	if _, err := st.CreatePaymentOrder(70001, "buyer", "Buyer", "pro_30d", "bank_transfer"); !errors.Is(err, ErrBankTransferUnavailable) {
		t.Fatalf("create unconfigured bank-transfer order error = %v, want ErrBankTransferUnavailable", err)
	}
	if peers := st.ListPeers(); len(peers) != 0 {
		t.Fatalf("unconfigured payment created a peer: %+v", peers)
	}
}

func TestBankTransferClaimGrantsAccessAndAdminApprovalIsIdempotent(t *testing.T) {
	st, path := openBankTransferStore(t)
	if err := st.UpdateBankTransferSettings(configuredBankTransfer()); err != nil {
		t.Fatalf("configure bank transfer: %v", err)
	}

	order, err := st.CreatePaymentOrder(70002, "buyer", "Buyer", "pro_30d", "bank_transfer")
	if err != nil {
		t.Fatalf("create order: %v", err)
	}
	if order.Status != "pending" || order.Provider != "bank_transfer" || order.Amount != 12.5 || order.Currency != "EUR" {
		t.Fatalf("unexpected bank-transfer order: %+v", order)
	}
	if order.BankTransfer == nil || order.BankTransfer.AccountDetails != "TEST-ACCOUNT-123" || order.BankTransfer.QRPayload != "test-bank-qr-payload" {
		t.Fatalf("order did not snapshot its payment destination: %+v", order.BankTransfer)
	}

	// Editing the bank settings later must not change the destination on an existing order.
	updatedSettings := configuredBankTransfer()
	updatedSettings.BankName = "Another Test Bank"
	if err := st.UpdateBankTransferSettings(updatedSettings); err != nil {
		t.Fatalf("update bank-transfer settings: %v", err)
	}
	persistedOrder, err := st.GetPaymentOrder(order.ID)
	if err != nil || persistedOrder.BankTransfer.BankName != "Example Bank" {
		t.Fatalf("existing order lost its original bank destination: order=%+v err=%v", persistedOrder, err)
	}

	if _, _, err := st.CompletePaymentOrder(order.ID); !errors.Is(err, ErrOrderProviderMismatch) {
		t.Fatalf("automatic completion accepted a pending bank transfer: err=%v", err)
	}
	peerBefore, err := st.GetPeer(order.PeerID)
	if err != nil {
		t.Fatal(err)
	}
	if peerBefore.Enabled || peerBefore.ExpiresAt != nil {
		t.Fatalf("subscription was active before transfer report: %+v", peerBefore)
	}

	if _, err := st.ReportBankTransferPayment(order.ID, 70003); !errors.Is(err, ErrOrderNotOwned) {
		t.Fatalf("another Telegram account reported the order: err=%v", err)
	}
	reported, err := st.ReportBankTransferPayment(order.ID, 70002)
	if err != nil || reported.Status != "awaiting_review" || reported.TransferReportedAt == nil {
		t.Fatalf("report bank transfer = %+v, err=%v", reported, err)
	}
	firstReportedAt := *reported.TransferReportedAt
	reportedAgain, err := st.ReportBankTransferPayment(order.ID, 70002)
	if err != nil || reportedAgain.Status != "awaiting_review" || !reportedAgain.TransferReportedAt.Equal(firstReportedAt) {
		t.Fatalf("repeated report was not idempotent: order=%+v err=%v", reportedAgain, err)
	}
	if _, _, err := st.CompletePaymentOrder(order.ID); !errors.Is(err, ErrOrderProviderMismatch) {
		t.Fatalf("automatic completion accepted a user report: err=%v", err)
	}
	peerAfterReport, err := st.GetPeer(order.PeerID)
	if err != nil || !peerAfterReport.Enabled || peerAfterReport.ExpiresAt == nil || reported.AccessGrantedAt == nil {
		t.Fatalf("user report did not grant access: peer=%+v err=%v", peerAfterReport, err)
	}
	expiryAfterReport := *peerAfterReport.ExpiresAt

	approvedPeer, approvedOrder, err := st.ApproveBankTransferPayment(order.ID)
	if err != nil || approvedOrder.Status != "paid" || approvedOrder.PaidAt == nil || !approvedPeer.Enabled || approvedPeer.ExpiresAt == nil {
		t.Fatalf("admin approval did not complete the order: peer=%+v order=%+v err=%v", approvedPeer, approvedOrder, err)
	}
	firstExpiry := *approvedPeer.ExpiresAt
	if !firstExpiry.Equal(expiryAfterReport) {
		t.Fatal("approval extended subscription a second time")
	}
	approvedPeerAgain, approvedOrderAgain, err := st.ApproveBankTransferPayment(order.ID)
	if err != nil || approvedOrderAgain.Status != "paid" || approvedPeerAgain.ExpiresAt == nil || !approvedPeerAgain.ExpiresAt.Equal(firstExpiry) {
		t.Fatalf("repeated admin approval double-credited the order: peer=%+v order=%+v err=%v", approvedPeerAgain, approvedOrderAgain, err)
	}

	if err := st.Close(); err != nil {
		t.Fatalf("close store: %v", err)
	}
	reopened, err := Open(path, "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatalf("reopen store: %v", err)
	}
	defer reopened.Close()
	reloadedOrder, err := reopened.GetPaymentOrder(order.ID)
	if err != nil || reloadedOrder.Status != "paid" || reloadedOrder.BankTransfer.BankName != "Example Bank" {
		t.Fatalf("bank-transfer review state did not persist: order=%+v err=%v", reloadedOrder, err)
	}
}

func TestBankTransferCanUseConfiguredQRWithoutTextAccountDetails(t *testing.T) {
	st, _ := openBankTransferStore(t)
	settings := configuredBankTransfer()
	settings.BankName = ""
	settings.Recipient = ""
	settings.AccountDetails = ""
	settings.QRPayload = "verified-qr-payload-from-bank"
	if err := st.UpdateBankTransferSettings(settings); err != nil {
		t.Fatalf("configure QR-only bank transfer: %v", err)
	}
	order, err := st.CreatePaymentOrder(70005, "buyer", "Buyer", "pro_30d", "bank_transfer")
	if err != nil {
		t.Fatalf("create QR-only bank-transfer order: %v", err)
	}
	if order.BankTransfer == nil || order.BankTransfer.AccountDetails != "" || order.BankTransfer.QRPayload != "verified-qr-payload-from-bank" {
		t.Fatalf("QR-only transfer details were not preserved: %+v", order.BankTransfer)
	}
}

func TestBankTransferApprovalRejectsAutomaticGatewayOrder(t *testing.T) {
	st, _ := openBankTransferStore(t)
	order, err := st.CreatePaymentOrder(70004, "buyer", "Buyer", "pro_30d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := st.ApproveBankTransferPayment(order.ID); !errors.Is(err, ErrOrderProviderMismatch) {
		t.Fatalf("bank-transfer admin action accepted %s order: err=%v", order.Provider, err)
	}
}

func TestBankTransferBlocksRepeatedUnverifiedOrdersAndManualBlockPersists(t *testing.T) {
	st, _ := openBankTransferStore(t)
	if err := st.UpdateBankTransferSettings(configuredBankTransfer()); err != nil {
		t.Fatal(err)
	}
	first, err := st.CreatePaymentOrder(70006, "buyer", "Buyer", "pro_30d", "bank_transfer")
	if err != nil {
		t.Fatal(err)
	}
	second, err := st.CreatePaymentOrder(70006, "buyer", "Buyer", "pro_90d", "bank_transfer")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = st.ReportBankTransferPayment(first.ID, 70006); err != nil {
		t.Fatal(err)
	}
	before, _ := st.GetPeer(first.PeerID)
	if _, err = st.ReportBankTransferPayment(second.ID, 70006); err == nil {
		t.Fatal("another unverified order granted access")
	}
	after, _ := st.GetPeer(first.PeerID)
	if !before.ExpiresAt.Equal(*after.ExpiresAt) {
		t.Fatal("repeated claim extended access")
	}
	disabled := false
	if _, err = st.UpdatePeer(first.PeerID, UpdatePeerRequest{Enabled: &disabled}); err != nil {
		t.Fatal(err)
	}
	if _, err = st.ReportBankTransferPayment(first.ID, 70006); err == nil {
		t.Fatal("blocked account retrieved access")
	}
	if _, _, err = st.ApproveBankTransferPayment(first.ID); err != nil {
		t.Fatal(err)
	}
	peer, _ := st.GetPeer(first.PeerID)
	if allowed, _ := peer.IsAllowed(); allowed {
		t.Fatal("approval unblocked account")
	}
	if _, err = st.ReportBankTransferPayment(second.ID, 70006); err == nil {
		t.Fatal("new claim unblocked account")
	}
	enabled := true
	if _, err = st.UpdatePeer(first.PeerID, UpdatePeerRequest{Enabled: &enabled}); err != nil {
		t.Fatal(err)
	}
	if _, err = st.ReportBankTransferPayment(second.ID, 70006); err != nil {
		t.Fatalf("manual unblock failed: %v", err)
	}
}
