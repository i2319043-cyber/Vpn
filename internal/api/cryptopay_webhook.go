package api

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"math/big"
	"net/http"
	"strconv"
	"strings"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

const maxCryptoPayWebhookBodyBytes = 1 << 20

type cryptoPayWebhookUpdate struct {
	UpdateType string `json:"update_type"`
	Payload    struct {
		InvoiceID    int64  `json:"invoice_id"`
		CurrencyType string `json:"currency_type"`
		Asset        string `json:"asset"`
		Amount       string `json:"amount"`
		PaidAsset    string `json:"paid_asset"`
		PaidAmount   string `json:"paid_amount"`
		Status       string `json:"status"`
		OrderPayload string `json:"payload"`
	} `json:"payload"`
}

// handleCryptoPayWebhook accepts only signed Crypto Pay invoice_paid notifications for a
// pending USDT Crypto Pay order. Crypto Pay signs the raw body with HMAC-SHA-256; the HMAC key
// is SHA-256(Crypto Pay API token), not the generic AstraVPN webhook secret.
func (s *Server) handleCryptoPayWebhook(w http.ResponseWriter, r *http.Request) {
	if strings.TrimSpace(s.cryptoPayAPIToken) == "" {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "Crypto Pay webhook verification is not configured"})
		return
	}

	r.Body = http.MaxBytesReader(w, r.Body, maxCryptoPayWebhookBodyBytes)
	rawBody, err := io.ReadAll(r.Body)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid webhook body"})
		return
	}
	if !verifyCryptoPayWebhookSignature(s.cryptoPayAPIToken, rawBody, r.Header.Get("Crypto-Pay-API-Signature")) {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "invalid Crypto Pay signature"})
		return
	}

	var update cryptoPayWebhookUpdate
	if err := json.Unmarshal(rawBody, &update); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid Crypto Pay webhook JSON"})
		return
	}
	invoice := update.Payload
	if update.UpdateType != "invoice_paid" || invoice.Status != "paid" || invoice.InvoiceID <= 0 {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "webhook is not a paid Crypto Pay invoice"})
		return
	}
	orderID := strings.TrimSpace(invoice.OrderPayload)
	if orderID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "missing order payload"})
		return
	}

	ord, err := s.store.GetPaymentOrder(orderID)
	if err != nil {
		if errors.Is(err, store.ErrOrderNotFound) {
			writeJSON(w, http.StatusNotFound, map[string]any{"error": "payment order not found"})
			return
		}
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "could not load payment order"})
		return
	}
	if ord.Provider != "cryptobot" || ord.Currency != "USDT" {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "payment order does not match Crypto Pay USDT"})
		return
	}
	if ord.Status != "pending" && ord.Status != "paid" {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "payment order is not pending"})
		return
	}
	if invoice.CurrencyType != "crypto" || invoice.Asset != "USDT" || !cryptoPayAmountMatchesOrder(invoice.Amount, ord.Amount) {
		writeJSON(w, http.StatusUnprocessableEntity, map[string]any{"error": "Crypto Pay invoice currency or amount does not match the order"})
		return
	}
	// Crypto Pay's paid_asset/paid_amount fields are documented for fiat-priced invoices.
	// If they are present on a crypto invoice, still require them to agree with the USDT order.
	if (invoice.PaidAsset != "" || invoice.PaidAmount != "") &&
		(invoice.PaidAsset != "USDT" || !cryptoPayAmountMatchesOrder(invoice.PaidAmount, ord.Amount)) {
		writeJSON(w, http.StatusUnprocessableEntity, map[string]any{"error": "Crypto Pay paid amount does not match the order"})
		return
	}

	if _, _, err := s.store.CompletePaymentOrder(orderID); err != nil {
		if errors.Is(err, store.ErrOrderNotPending) {
			writeJSON(w, http.StatusConflict, map[string]any{"error": "payment order is not pending"})
			return
		}
		if errors.Is(err, store.ErrOrderNotFound) || errors.Is(err, store.ErrPeerNotFound) {
			writeJSON(w, http.StatusNotFound, map[string]any{"error": "payment order or subscription not found"})
			return
		}
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "could not complete payment order"})
		return
	}

	// Crypto Pay retries failed deliveries. Store completion is idempotent, so repeated signed
	// invoice_paid updates get the same success response without adding subscription days twice.
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func verifyCryptoPayWebhookSignature(apiToken string, body []byte, signature string) bool {
	if strings.TrimSpace(apiToken) == "" {
		return false
	}
	signatureBytes, err := hex.DecodeString(strings.TrimSpace(signature))
	if err != nil || len(signatureBytes) != sha256.Size {
		return false
	}

	secret := sha256.Sum256([]byte(apiToken))
	mac := hmac.New(sha256.New, secret[:])
	_, _ = mac.Write(body)
	return hmac.Equal(mac.Sum(nil), signatureBytes)
}

func cryptoPayAmountMatchesOrder(rawAmount string, orderAmount float64) bool {
	actual, ok := parseCryptoPayDecimal(rawAmount)
	if !ok || actual.Sign() <= 0 || orderAmount <= 0 {
		return false
	}
	expected, ok := parseCryptoPayDecimal(strconv.FormatFloat(orderAmount, 'f', 2, 64))
	return ok && actual.Cmp(expected) == 0
}

func parseCryptoPayDecimal(raw string) (*big.Rat, bool) {
	value := strings.TrimSpace(raw)
	if value == "" {
		return nil, false
	}
	if strings.HasPrefix(value, ".") {
		value = "0" + value
	}
	if strings.Count(value, ".") > 1 || strings.HasSuffix(value, ".") {
		return nil, false
	}
	for _, ch := range value {
		if (ch < '0' || ch > '9') && ch != '.' {
			return nil, false
		}
	}
	amount, ok := new(big.Rat).SetString(value)
	return amount, ok
}
