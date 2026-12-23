package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
)

func TestYooKassaPaymentButtonsRequireCredentials(t *testing.T) {
	countYooKassaButtons := func(bot *BotService) int {
		count := 0
		for _, row := range bot.mainMenuKeyboard() {
			for _, button := range row {
				if strings.HasSuffix(button.CallbackData, ":yookassa") {
					count++
				}
			}
		}
		return count
	}
	if got := countYooKassaButtons(&BotService{}); got != 0 {
		t.Fatalf("YooKassa buttons without credentials = %d, want 0", got)
	}
	configured := &BotService{yookassaShopID: "shop", yookassaSecret: "secret"}
	if got := countYooKassaButtons(configured); got != 3 {
		t.Fatalf("YooKassa buttons with credentials = %d, want 3", got)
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
	if !strings.Contains(text, "Оплата YooKassa не настроена") {
		t.Fatalf("old card button response = %q", text)
	}
}
