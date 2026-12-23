package api

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"

	qrcode "github.com/skip2/go-qrcode"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

// GenerateQRBase64PNG encodes any text (such as subscription token or astra:// URI) into a PNG data URL.
func GenerateQRBase64PNG(content string) (string, error) {
	pngBytes, err := qrcode.Encode(content, qrcode.Medium, 240)
	if err != nil {
		return "", err
	}
	return "data:image/png;base64," + base64.StdEncoding.EncodeToString(pngBytes), nil
}

func (s *Server) handlePeerQRPNG(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	p, err := s.store.GetPeer(id)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	// Encode deep-link payload understood by the Android QR scanner: astra-sub://<host>/sub_<token>
	qrPayload := fmt.Sprintf("astra-sub://%s/%s", r.Host, p.SubscriptionToken)
	if r.URL.Query().Get("mode") == "uri" {
		if cfg, err := s.store.ExportClientProfile(id); err == nil {
			if uri, err := cfg.ToAstraURI(); err == nil {
				qrPayload = uri
			}
		}
	}

	pngBytes, err := qrcode.Encode(qrPayload, qrcode.Medium, 280)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": err.Error()})
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(pngBytes)
}

func (s *Server) handleBillingPlans(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"plans": s.store.GetTariffPlans(),
	})
}

func (s *Server) handleGetBillingPricing(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"pricing": s.store.GetBillingPricing(),
		"plans":   s.store.GetTariffPlans(),
	})
}

func (s *Server) handleUpdateBillingPricing(w http.ResponseWriter, r *http.Request) {
	var pricing store.BillingPricing
	if err := json.NewDecoder(r.Body).Decode(&pricing); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	if err := s.store.UpdateBillingPricing(pricing); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"pricing": s.store.GetBillingPricing(),
		"plans":   s.store.GetTariffPlans(),
	})
}

func (s *Server) handleGetBankTransferSettings(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"bank_transfer": s.store.GetBankTransferSettings(),
	})
}

func (s *Server) handleUpdateBankTransferSettings(w http.ResponseWriter, r *http.Request) {
	var settings store.BankTransferSettings
	if err := json.NewDecoder(r.Body).Decode(&settings); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	if err := s.store.UpdateBankTransferSettings(settings); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"bank_transfer": s.store.GetBankTransferSettings(),
	})
}

func (s *Server) handleBotUserStatus(w http.ResponseWriter, r *http.Request) {
	var tgID int64
	_, _ = fmt.Sscanf(r.URL.Query().Get("telegram_id"), "%d", &tgID)
	if tgID == 0 {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "telegram_id query parameter required"})
		return
	}
	p, found := s.store.GetPeerByTelegramID(tgID)
	if !found {
		writeJSON(w, http.StatusOK, map[string]any{
			"has_subscription": false,
			"plans":            s.store.GetTariffPlans(),
		})
		return
	}
	qrDataURL, _ := GenerateQRBase64PNG(p.SubscriptionToken)
	writeJSON(w, http.StatusOK, map[string]any{
		"has_subscription": true,
		"peer":             s.toPeerView(p),
		"qr_data_url":      qrDataURL,
		"plans":            s.store.GetTariffPlans(),
	})
}

func (s *Server) handleBotActivateTrial(w http.ResponseWriter, r *http.Request) {
	var body struct {
		TelegramUserID int64  `json:"telegram_user_id"`
		Username       string `json:"username"`
		DisplayName    string `json:"display_name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}

	p, ord, err := s.store.ActivateTelegramTrial(body.TelegramUserID, body.Username, body.DisplayName)
	if err != nil {
		status := http.StatusBadRequest
		if errors.Is(err, store.ErrTrialAlreadyUsed) {
			status = http.StatusConflict
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}
	qrDataURL, _ := GenerateQRBase64PNG(p.SubscriptionToken)
	writeJSON(w, http.StatusCreated, map[string]any{
		"peer":        s.toPeerView(p),
		"order":       ord,
		"qr_data_url": qrDataURL,
	})
}

func (s *Server) handleBotCreateOrder(w http.ResponseWriter, r *http.Request) {
	var body struct {
		TelegramUserID int64  `json:"telegram_user_id"`
		Username       string `json:"username"`
		DisplayName    string `json:"display_name"`
		PlanID         string `json:"plan_id"`
		Provider       string `json:"provider"` // "yookassa", "cryptobot", "tg_stars", "bank_transfer"
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	body.Provider = strings.ToLower(strings.TrimSpace(body.Provider))
	switch body.Provider {
	case "yookassa", "cryptobot", "tg_stars", "bank_transfer":
	default:
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "unsupported payment provider"})
		return
	}
	if body.Provider == "yookassa" && (s.yookassaShopID == "" || s.yookassaSecret == "") {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "YooKassa is not configured on the Control Plane"})
		return
	}
	if body.Provider == "cryptobot" && strings.TrimSpace(s.cryptoPayAPIToken) == "" {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "Crypto Pay is not configured on the Control Plane"})
		return
	}

	ord, err := s.store.CreatePaymentOrder(body.TelegramUserID, body.Username, body.DisplayName, body.PlanID, body.Provider)
	if err != nil {
		status := http.StatusBadRequest
		if errors.Is(err, store.ErrBankTransferUnavailable) {
			status = http.StatusServiceUnavailable
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}

	response := map[string]any{"order": ord}
	if ord.Provider != "bank_transfer" {
		scheme := "http"
		if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
			scheme = "https"
		}
		// Only automatic payment gateways have a webhook URL; bank transfers are approved in Admin.
		response["webhook_url"] = fmt.Sprintf("%s://%s/api/billing/v1/webhook/%s", scheme, r.Host, ord.Provider)
	}
	writeJSON(w, http.StatusCreated, response)
}

func (s *Server) handleBotCancelOrder(w http.ResponseWriter, r *http.Request) {
	ord, err := s.store.CancelPaymentOrder(r.PathValue("id"))
	if err != nil {
		status := http.StatusConflict
		if errors.Is(err, store.ErrOrderNotFound) {
			status = http.StatusNotFound
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"order": ord})
}

func (s *Server) handleBotReportBankTransfer(w http.ResponseWriter, r *http.Request) {
	var body struct {
		TelegramUserID int64 `json:"telegram_user_id"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil || body.TelegramUserID == 0 {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "telegram_user_id is required"})
		return
	}
	ord, err := s.store.ReportBankTransferPayment(r.PathValue("id"), body.TelegramUserID)
	if err != nil {
		status := http.StatusConflict
		switch {
		case errors.Is(err, store.ErrOrderNotFound):
			status = http.StatusNotFound
		case errors.Is(err, store.ErrOrderNotOwned):
			status = http.StatusForbidden
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}
	// Access is granted provisionally, but the order remains unpaid until an administrator verifies it.
	writeJSON(w, http.StatusOK, map[string]any{"order": ord, "ok": true})
}

func (s *Server) handleAdminApproveBankTransfer(w http.ResponseWriter, r *http.Request) {
	// Authentication-disabled installations cannot verify an administrator's identity.
	if s.authOff {
		writeJSON(w, http.StatusForbidden, map[string]any{"error": "bank-transfer approval requires administrator authentication"})
		return
	}
	peer, ord, err := s.store.ApproveBankTransferPayment(r.PathValue("id"))
	if err != nil {
		status := http.StatusConflict
		if errors.Is(err, store.ErrOrderNotFound) || errors.Is(err, store.ErrPeerNotFound) {
			status = http.StatusNotFound
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":                 true,
		"order":              ord,
		"subscription_token": peer.SubscriptionToken,
	})
}

// starsPaymentDetails are relayed only by the authenticated bot from Telegram updates.
type starsPaymentDetails struct {
	OrderID        string `json:"order_id"`
	TelegramUserID int64  `json:"telegram_user_id"`
	Currency       string `json:"currency"`
	TotalAmount    int64  `json:"total_amount"`
	ExternalID     string `json:"external_id"`
}

func matchesStarsOrder(ord *store.PaymentOrder, details starsPaymentDetails, allowPaid bool) bool {
	return ord != nil && ord.Provider == "tg_stars" &&
		(ord.Status == "pending" || (allowPaid && ord.Status == "paid")) &&
		details.TelegramUserID > 0 && ord.TelegramUserID == details.TelegramUserID &&
		details.Currency == "XTR" && ord.Currency == "XTR" &&
		details.TotalAmount > 0 && ord.Amount == float64(details.TotalAmount)
}

// handleStarsPreCheckout validates the invoice before the bot authorizes Telegram to charge a user.
func (s *Server) handleStarsPreCheckout(w http.ResponseWriter, r *http.Request) {
	if !s.hasValidSession(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "authentication required"})
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	var details starsPaymentDetails
	if json.NewDecoder(r.Body).Decode(&details) != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON"})
		return
	}
	ord, err := s.store.GetPaymentOrder(details.OrderID)
	if err != nil || !matchesStarsOrder(ord, details, false) {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "invalid Stars order"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

// handlePaymentWebhook processes non-Crypto Pay payment notifications. Crypto Pay has a separate
// strict signature/event validation path and cannot be bypassed with Admin auth or the generic HMAC.
func (s *Server) handlePaymentWebhook(w http.ResponseWriter, r *http.Request) {
	provider := strings.ToLower(strings.TrimSpace(r.PathValue("provider")))
	if provider == "cryptobot" {
		s.handleCryptoPayWebhook(w, r)
		return
	}
	if provider != "yookassa" && provider != "tg_stars" {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": "unsupported payment provider"})
		return
	}
	// Telegram payment updates are forwarded by our bot, not by Telegram directly. Require
	// an authenticated Control Plane session for that provider; YooKassa is verified via its API.
	if provider == "tg_stars" && !s.hasValidSession(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "authentication required"})
		return
	}

	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	rawBody, err := io.ReadAll(r.Body)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "read body failed"})
		return
	}

	// YooKassa notifications are not authenticated by an HMAC header. Treat them only as
	// prompts to query the authenticated YooKassa API; Telegram Stars remains bot-session-authenticated.
	// Parse payment notifications or the authenticated Telegram Stars callback.
	var payload struct {
		Event   string `json:"event"`
		OrderID string `json:"order_id"`
		Object  struct {
			ID     string `json:"id"`
			Status string `json:"status"`
			Amount struct {
				Value    string `json:"value"`
				Currency string `json:"currency"`
			} `json:"amount"`
			Metadata struct {
				OrderID string `json:"order_id"`
			} `json:"metadata"`
		} `json:"object"`
	}
	if err := json.Unmarshal(rawBody, &payload); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid webhook JSON"})
		return
	}

	orderID := payload.OrderID
	var confirmedPayment *yooKassaPayment
	if provider == "yookassa" {
		if payload.Event != "payment.succeeded" || strings.TrimSpace(payload.Object.ID) == "" {
			writeJSON(w, http.StatusUnprocessableEntity, map[string]any{"error": "invalid YooKassa notification event or payment ID"})
			return
		}
		confirmedPayment, err = s.getYooKassaPayment(r.Context(), payload.Object.ID)
		if err != nil {
			status := http.StatusBadGateway
			if errors.Is(err, errYooKassaNotConfigured) {
				status = http.StatusServiceUnavailable
			}
			writeJSON(w, status, map[string]any{"error": "could not verify payment with YooKassa"})
			return
		}
		if strings.TrimSpace(confirmedPayment.Metadata.OrderID) == "" {
			writeJSON(w, http.StatusUnprocessableEntity, map[string]any{"error": "YooKassa payment has no order metadata"})
			return
		}
		if confirmedPayment.Status != "succeeded" || !confirmedPayment.Paid {
			// A delayed API state must be retryable: do not acknowledge a succeeded notification
			// until the provider's authoritative payment resource has caught up.
			writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "YooKassa has not confirmed the payment yet"})
			return
		}
		orderID = confirmedPayment.Metadata.OrderID
	}
	if orderID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "missing order_id in webhook payload"})
		return
	}

	ord, err := s.store.GetPaymentOrder(orderID)
	if err != nil {
		if errors.Is(err, store.ErrOrderNotFound) {
			writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
			return
		}
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "could not load payment order"})
		return
	}
	if provider == "tg_stars" {
		var details starsPaymentDetails
		if json.Unmarshal(rawBody, &details) != nil || strings.TrimSpace(details.ExternalID) == "" || !matchesStarsOrder(ord, details, true) {
			writeJSON(w, http.StatusConflict, map[string]any{"error": "invalid Stars payment details"})
			return
		}
	}
	if ord.Provider != provider {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "payment order provider does not match webhook"})
		return
	}
	if provider == "yookassa" &&
		(confirmedPayment.Metadata.OrderID != ord.ID || confirmedPayment.Amount.Currency != ord.Currency ||
			!cryptoPayAmountMatchesOrder(confirmedPayment.Amount.Value, ord.Amount)) {
		writeJSON(w, http.StatusUnprocessableEntity, map[string]any{"error": "YooKassa API payment metadata, currency, or amount does not match the order"})
		return
	}
	if ord.Status != "pending" && ord.Status != "paid" {
		writeJSON(w, http.StatusConflict, map[string]any{"error": "payment order is not pending"})
		return
	}

	peer, completed, err := s.store.CompletePaymentOrder(orderID)
	if err != nil {
		status := http.StatusInternalServerError
		if errors.Is(err, store.ErrOrderNotFound) || errors.Is(err, store.ErrPeerNotFound) {
			status = http.StatusNotFound
		} else if errors.Is(err, store.ErrOrderNotPending) {
			status = http.StatusConflict
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}

	qrDataURL, _ := GenerateQRBase64PNG(peer.SubscriptionToken)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":          true,
		"provider":    provider,
		"order":       completed,
		"peer":        s.toPeerView(peer),
		"qr_data_url": qrDataURL,
	})
}

func (s *Server) handleAdminListOrders(w http.ResponseWriter, r *http.Request) {
	orders, revenueRUB := s.store.ListOrders()
	writeJSON(w, http.StatusOK, map[string]any{
		"orders":            orders,
		"total_revenue_rub": revenueRUB,
		"plans":             s.store.GetTariffPlans(),
	})
}
