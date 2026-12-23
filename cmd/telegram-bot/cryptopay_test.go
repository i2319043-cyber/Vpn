package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(req *http.Request) (*http.Response, error) {
	return f(req)
}

func TestCreateCryptoBotInvoiceRequiresConfiguredToken(t *testing.T) {
	bot := &BotService{}
	url, err := bot.createCryptoBotInvoice("ord_test", "Monthly", 2.20)
	if err == nil || url != "" {
		t.Fatalf("missing API token returned URL %q and error %v, want an error and no URL", url, err)
	}
}

func TestCreateCryptoBotInvoiceChecksProviderResponseAndReturnsURL(t *testing.T) {
	const token = "crypto-pay-test-token"
	var responseBody = `{"ok":true,"result":{"invoice_id":123,"bot_invoice_url":"https://t.me/CryptoBot?start=invoice","pay_url":"https://pay.crypt.bot/invoice"}}`
	bot := &BotService{
		cryptobotToken: token,
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.String() != "https://pay.crypt.bot/api/createInvoice" {
				t.Errorf("request URL = %q", req.URL.String())
			}
			if got := req.Header.Get("Crypto-Pay-API-Token"); got != token {
				t.Errorf("Crypto-Pay-API-Token = %q", got)
			}
			body, err := io.ReadAll(req.Body)
			if err != nil {
				t.Errorf("read request body: %v", err)
			}
			var invoice map[string]any
			if err := json.Unmarshal(body, &invoice); err != nil {
				t.Errorf("decode request body: %v", err)
			} else {
				if invoice["currency_type"] != "crypto" || invoice["asset"] != "USDT" || invoice["amount"] != "2.20" || invoice["payload"] != "ord_test" {
					t.Errorf("createInvoice request = %#v", invoice)
				}
			}
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     make(http.Header),
				Body:       io.NopCloser(strings.NewReader(responseBody)),
				Request:    req,
			}, nil
		})},
	}

	url, err := bot.createCryptoBotInvoice("ord_test", "Monthly", 2.20)
	if err != nil {
		t.Fatalf("createCryptoBotInvoice failed: %v", err)
	}
	if url != "https://t.me/CryptoBot?start=invoice" {
		t.Fatalf("invoice URL = %q", url)
	}
}

func TestCryptoPayInvoiceFailureKeepsOrderPendingWithoutClaimingCheckoutSuccess(t *testing.T) {
	var (
		stateMu     sync.Mutex
		cancelCalls int
		sentMessage string
	)
	controlPlane := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/billing/v1/orders":
			w.WriteHeader(http.StatusCreated)
			_, _ = io.WriteString(w, `{"order":{"id":"ord_test","plan_name":"Monthly","amount":2.2,"currency":"USDT","provider":"cryptobot"}}`)
		case "/api/billing/v1/orders/ord_test/cancel":
			stateMu.Lock()
			cancelCalls++
			stateMu.Unlock()
			_, _ = io.WriteString(w, `{"order":{"id":"ord_test","status":"canceled"}}`)
		default:
			http.NotFound(w, r)
		}
	}))
	defer controlPlane.Close()

	bot := &BotService{
		botToken:        "test-telegram-token",
		controlPlaneURL: controlPlane.URL,
		adminToken:      "test-admin-token",
		cryptobotToken:  "test-crypto-pay-token",
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == controlPlane.Listener.Addr().String() {
				return http.DefaultTransport.RoundTrip(req)
			}
			body := `{"ok":true}`
			if req.URL.Host == "pay.crypt.bot" {
				body = `{"ok":false,"error":{"name":"INTERNAL_ERROR"}}`
			} else if req.URL.Host == "api.telegram.org" && strings.Contains(req.URL.Path, "/sendMessage") {
				requestBody, err := io.ReadAll(req.Body)
				if err != nil {
					t.Errorf("read Telegram sendMessage body: %v", err)
				}
				var message struct {
					Text string `json:"text"`
				}
				if err := json.Unmarshal(requestBody, &message); err != nil {
					t.Errorf("decode Telegram sendMessage body: %v", err)
				} else {
					stateMu.Lock()
					sentMessage = message.Text
					stateMu.Unlock()
				}
			}
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     make(http.Header),
				Body:       io.NopCloser(strings.NewReader(body)),
				Request:    req,
			}, nil
		})},
	}
	bot.handleUpdate(tgUpdate{CallbackQuery: &tgCallbackQuery{
		ID:   "callback-test",
		From: tgUser{ID: 45001, FirstName: "Buyer"},
		Message: &tgMessage{
			Chat: tgChat{ID: 45001},
		},
		Data: "buy:pro_30d:cryptobot",
	}})

	stateMu.Lock()
	gotCancelCalls := cancelCalls
	message := sentMessage
	stateMu.Unlock()
	if gotCancelCalls != 0 {
		t.Fatalf("ambiguous provider failure canceled the order %d times; keep it pending for a possible verified webhook", gotCancelCalls)
	}
	if strings.Contains(message, "Счёт сформирован") || strings.Contains(message, "Оплата прошла") {
		t.Fatalf("bot claimed checkout success after invoice creation failed: %q", message)
	}
	if !strings.Contains(message, "оставлен в ожидании") || !strings.Contains(message, "ord_test") {
		t.Fatalf("failure message must explain the pending order and include its id: %q", message)
	}
}

func TestCreateCryptoBotInvoiceRejectsFailedOrIncompleteResponses(t *testing.T) {
	cases := []struct {
		name       string
		statusCode int
		body       string
	}{
		{"HTTP error", http.StatusUnauthorized, `{"ok":false}`},
		{"provider error", http.StatusOK, `{"ok":false,"error":{"name":"BAD_REQUEST"}}`},
		{"missing payment URL", http.StatusOK, `{"ok":true,"result":{"invoice_id":123}}`},
		{"invalid payment URL", http.StatusOK, `{"ok":true,"result":{"bot_invoice_url":"javascript:alert(1)"}}`},
		{"insecure payment URL", http.StatusOK, `{"ok":true,"result":{"bot_invoice_url":"http://pay.crypt.bot/invoice"}}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			bot := &BotService{
				cryptobotToken: "crypto-pay-test-token",
				httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
					return &http.Response{
						StatusCode: tc.statusCode,
						Header:     make(http.Header),
						Body:       io.NopCloser(strings.NewReader(tc.body)),
						Request:    req,
					}, nil
				})},
			}
			url, err := bot.createCryptoBotInvoice("ord_test", "Monthly", 2.20)
			if err == nil || url != "" {
				t.Fatalf("response unexpectedly accepted: URL=%q err=%v", url, err)
			}
		})
	}
}
