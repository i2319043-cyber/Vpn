package api

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

var errYooKassaNotConfigured = errors.New("YooKassa API credentials are not configured")

type yooKassaPayment struct {
	ID     string `json:"id"`
	Status string `json:"status"`
	Paid   bool   `json:"paid"`
	Amount struct {
		Value    string `json:"value"`
		Currency string `json:"currency"`
	} `json:"amount"`
	Metadata struct {
		OrderID string `json:"order_id"`
	} `json:"metadata"`
}

// getYooKassaPayment asks YooKassa's authenticated API for the canonical payment state.
// Webhook JSON is only a notification that prompts this lookup; it is never proof of payment.
func (s *Server) getYooKassaPayment(ctx context.Context, paymentID string) (*yooKassaPayment, error) {
	if s.yookassaShopID == "" || s.yookassaSecret == "" {
		return nil, errYooKassaNotConfigured
	}
	paymentID = strings.TrimSpace(paymentID)
	if paymentID == "" || len(paymentID) > 128 {
		return nil, fmt.Errorf("invalid YooKassa payment ID")
	}
	for _, ch := range paymentID {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '-' || ch == '_') {
			return nil, fmt.Errorf("invalid YooKassa payment ID")
		}
	}

	baseURL := strings.TrimRight(s.yookassaAPIBaseURL, "/")
	if baseURL == "" {
		baseURL = "https://api.yookassa.ru/v3"
	}
	endpoint := baseURL + "/payments/" + url.PathEscape(paymentID)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, err
	}
	req.SetBasicAuth(s.yookassaShopID, s.yookassaSecret)
	req.Header.Set("Accept", "application/json")

	client := s.yookassaHTTPClient
	if client == nil {
		client = &http.Client{Timeout: 8 * time.Second}
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("YooKassa API request failed: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return nil, fmt.Errorf("YooKassa API returned HTTP %d", resp.StatusCode)
	}

	var payment yooKassaPayment
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&payment); err != nil {
		return nil, fmt.Errorf("invalid YooKassa API response: %w", err)
	}
	if payment.ID != paymentID {
		return nil, fmt.Errorf("YooKassa API payment ID mismatch")
	}
	return &payment, nil
}
