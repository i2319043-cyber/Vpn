package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

func TestBankTransferButtonsAppearOnlyWhenConfigured(t *testing.T) {
	bot := &BotService{}
	for _, row := range bot.mainMenuKeyboard() {
		for _, button := range row {
			if strings.Contains(button.CallbackData, ":bank_transfer") {
				t.Fatalf("bank-transfer button appeared while method is disabled: %+v", button)
			}
		}
	}

	bot.bankTransferSettings = botBankTransferSettings{
		Enabled:  true,
		Currency: "SEK",
		Prices: map[string]float64{
			"pro_30d":  19.5,
			"pro_90d":  49,
			"pro_365d": 199,
		},
	}
	found := false
	for _, row := range bot.mainMenuKeyboard() {
		for _, button := range row {
			if button.CallbackData == "buy:pro_30d:bank_transfer" {
				found = true
				if !strings.Contains(button.Text, "SEK") || !strings.Contains(button.Text, "19.5") {
					t.Fatalf("bank-transfer button does not reflect configured currency/price: %+v", button)
				}
			}
		}
	}
	if !found {
		t.Fatal("configured bank-transfer option was not added to the bot menu")
	}
}

func TestBankTransferOrderDisplaysConfiguredDetailsAndManualReviewWarning(t *testing.T) {
	var (
		mu          sync.Mutex
		messageText string
		keyboard    [][]inlineButton
	)
	controlPlane := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/billing/v1/orders" {
			http.NotFound(w, r)
			return
		}
		w.WriteHeader(http.StatusCreated)
		_, _ = io.WriteString(w, `{"order":{"id":"ord_bank_test","plan_name":"Astra Pro — 1 месяц","amount":19.5,"currency":"SEK","provider":"bank_transfer","bank_transfer":{"country":"Testland","currency":"SEK","bank_name":"Example Bank","recipient":"AstraVPN Test Recipient","account_details":"TEST-ACCOUNT-123","instructions":"Use order ID as reference."}}}`)
	}))
	defer controlPlane.Close()

	bot := &BotService{
		botToken:        "test-telegram-token",
		controlPlaneURL: controlPlane.URL,
		adminToken:      "test-admin-token",
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == controlPlane.Listener.Addr().String() {
				return http.DefaultTransport.RoundTrip(req)
			}
			body := `{"ok":true}`
			if req.URL.Host == "api.telegram.org" && strings.Contains(req.URL.Path, "/sendMessage") {
				requestBody, err := io.ReadAll(req.Body)
				if err != nil {
					t.Errorf("read Telegram message body: %v", err)
				}
				var sent struct {
					Text        string `json:"text"`
					ReplyMarkup struct {
						InlineKeyboard [][]inlineButton `json:"inline_keyboard"`
					} `json:"reply_markup"`
				}
				if err := json.Unmarshal(requestBody, &sent); err != nil {
					t.Errorf("decode Telegram message: %v", err)
				} else {
					mu.Lock()
					messageText = sent.Text
					keyboard = sent.ReplyMarkup.InlineKeyboard
					mu.Unlock()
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
		ID:   "buy-callback",
		From: tgUser{ID: 81003, FirstName: "Buyer"},
		Message: &tgMessage{
			Chat: tgChat{ID: 81003},
		},
		Data: "buy:pro_30d:bank_transfer",
	}})

	mu.Lock()
	text := messageText
	buttons := keyboard
	mu.Unlock()
	for _, expected := range []string{"TESTLAND", "SEK", "Example Bank", "TEST-ACCOUNT-123", "ord_bank_test", "платёж будет проверен", "аккаунт может быть заблокирован", "сразу получите доступ"} {
		if !strings.Contains(strings.ToUpper(text), strings.ToUpper(expected)) {
			t.Errorf("bank-transfer order message does not include %q: %s", expected, text)
		}
	}
	if strings.Contains(strings.ToLower(text), "оплата подтверждена") || strings.Contains(strings.ToLower(text), "оплата поступила") {
		t.Fatalf("bank-transfer order message claims payment or activation: %s", text)
	}
	if len(buttons) != 1 || len(buttons[0]) != 1 || buttons[0][0].Text != "Я перевёл" || buttons[0][0].CallbackData != "transfer_sent:ord_bank_test" {
		t.Fatalf("unexpected manual-review button: %+v", buttons)
	}
}

func TestSendBankTransferQRUploadsPNGToTelegram(t *testing.T) {
	var (
		contentType string
		uploaded    []byte
	)
	bot := &BotService{
		botToken: "test-telegram-token",
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == "api.telegram.org" && strings.Contains(req.URL.Path, "/sendPhoto") {
				contentType = req.Header.Get("Content-Type")
				var err error
				uploaded, err = io.ReadAll(req.Body)
				if err != nil {
					t.Errorf("read Telegram photo upload: %v", err)
				}
			}
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     make(http.Header),
				Body:       io.NopCloser(strings.NewReader(`{"ok":true}`)),
				Request:    req,
			}, nil
		})},
	}
	if err := bot.sendBankTransferQR(81005, "ord_qr_test", "verified-payload-from-bank"); err != nil {
		t.Fatalf("sendBankTransferQR returned error: %v", err)
	}
	if !strings.HasPrefix(contentType, "multipart/form-data; boundary=") {
		t.Fatalf("Telegram QR upload content type = %q", contentType)
	}
	pngSignature := []byte{0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a}
	if !strings.Contains(string(uploaded), `filename="bank-transfer.png"`) || !bytes.Contains(uploaded, pngSignature) {
		t.Fatalf("Telegram request did not contain a PNG QR upload: %q", contentType)
	}
}

func TestBankTransferReportButtonDeliversAccessPendingReview(t *testing.T) {
	var (
		mu          sync.Mutex
		messageText string
		receivedID  int64
	)
	controlPlane := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/billing/v1/orders/ord_bank_test/transfer-submitted" {
			http.NotFound(w, r)
			return
		}
		var body struct {
			TelegramUserID int64 `json:"telegram_user_id"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Errorf("decode transfer report: %v", err)
		}
		mu.Lock()
		receivedID = body.TelegramUserID
		mu.Unlock()
		_, _ = io.WriteString(w, `{"ok":true,"order":{"status":"awaiting_review","subscription_token":"sub_test_key"}}`)
	}))
	defer controlPlane.Close()

	bot := &BotService{
		botToken:        "test-telegram-token",
		controlPlaneURL: controlPlane.URL,
		adminToken:      "test-admin-token",
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == controlPlane.Listener.Addr().String() {
				return http.DefaultTransport.RoundTrip(req)
			}
			body := `{"ok":true}`
			if req.URL.Host == "api.telegram.org" && strings.Contains(req.URL.Path, "/sendMessage") {
				requestBody, err := io.ReadAll(req.Body)
				if err != nil {
					t.Errorf("read Telegram message body: %v", err)
				}
				var sent struct {
					Text string `json:"text"`
				}
				if err := json.Unmarshal(requestBody, &sent); err != nil {
					t.Errorf("decode Telegram message: %v", err)
				} else {
					mu.Lock()
					messageText = sent.Text
					mu.Unlock()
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
		ID:   "transfer-callback",
		From: tgUser{ID: 81004, FirstName: "Buyer"},
		Message: &tgMessage{
			Chat: tgChat{ID: 81004},
		},
		Data: "transfer_sent:ord_bank_test",
	}})

	mu.Lock()
	id := receivedID
	text := messageText
	mu.Unlock()
	if id != 81004 {
		t.Fatalf("transfer report Telegram ID = %d, want 81004", id)
	}
	if !strings.Contains(text, "Платёж находится на проверке") ||
		!strings.Contains(text, "заблокирован") ||
		!strings.Contains(text, "sub_test_key") {
		t.Fatalf("bot response did not clearly state that payment is unconfirmed: %s", text)
	}
	if strings.Contains(strings.ToLower(text), "оплата поступила") || strings.Contains(strings.ToLower(text), "оплата принята") {
		t.Fatalf("bot claimed activation/payment after the user report: %s", text)
	}
}
