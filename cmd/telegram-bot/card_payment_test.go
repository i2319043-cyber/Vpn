package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
)

func TestCardPaymentsAreAbsentFromMenu(t *testing.T) {
	bot := &BotService{bankTransferSettings: botBankTransferSettings{Enabled: true}}
	found := map[string]bool{}
	for _, row := range bot.mainMenuKeyboard() {
		for _, button := range row {
			if strings.Contains(button.CallbackData, ":yookassa") {
				t.Fatalf("card payment button still visible: %+v", button)
			}
			for _, provider := range []string{"tg_stars", "cryptobot", "bank_transfer"} {
				if strings.HasSuffix(button.CallbackData, ":"+provider) {
					found[provider] = true
				}
			}
		}
	}
	for _, provider := range []string{"tg_stars", "cryptobot", "bank_transfer"} {
		if !found[provider] {
			t.Errorf("payment method %s missing from menu", provider)
		}
	}
}

func TestOldCardButtonDoesNotCreateOrder(t *testing.T) {
	var text string
	bot := &BotService{
		botToken: "test-token",
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host != "api.telegram.org" {
				t.Errorf("unexpected non-Telegram request: %s", req.URL.Host)
			}
			if strings.HasSuffix(req.URL.Path, "/sendMessage") {
				var message struct {
					Text string `json:"text"`
				}
				if err := json.NewDecoder(req.Body).Decode(&message); err != nil {
					t.Errorf("decode message: %v", err)
				}
				text = message.Text
			}
			return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"ok":true}`)), Request: req}, nil
		})},
	}
	bot.handleUpdate(tgUpdate{CallbackQuery: &tgCallbackQuery{
		ID: "old-card-button", From: tgUser{ID: 42}, Message: &tgMessage{Chat: tgChat{ID: 42}}, Data: "buy:pro_30d:yookassa",
	}})
	if !strings.Contains(text, "Оплата картой пока не настроена") {
		t.Fatalf("old card button response = %q", text)
	}
}
