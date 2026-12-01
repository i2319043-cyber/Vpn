package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

// Telegram Bot API structures (zero external dependencies)
type tgUpdateResponse struct {
	OK     bool       `json:"ok"`
	Result []tgUpdate `json:"result"`
}

type tgUpdate struct {
	UpdateID      int64            `json:"update_id"`
	Message       *tgMessage       `json:"message,omitempty"`
	CallbackQuery *tgCallbackQuery `json:"callback_query,omitempty"`
}

type tgUser struct {
	ID        int64  `json:"id"`
	FirstName string `json:"first_name"`
	Username  string `json:"username"`
}

type tgChat struct {
	ID int64 `json:"id"`
}

type tgMessage struct {
	MessageID int64  `json:"message_id"`
	From      tgUser `json:"from"`
	Chat      tgChat `json:"chat"`
	Text      string `json:"text"`
}

type tgCallbackQuery struct {
	ID      string     `json:"id"`
	From    tgUser     `json:"from"`
	Message *tgMessage `json:"message"`
	Data    string     `json:"data"`
}

type inlineButton struct {
	Text         string `json:"text"`
	CallbackData string `json:"callback_data,omitempty"`
	URL          string `json:"url,omitempty"`
}

type BotService struct {
	botToken        string
	controlPlaneURL string
	adminToken      string
	apkDownloadURL  string
	httpClient      *http.Client
}

func main() {
	var (
		botToken       = flag.String("bot-token", os.Getenv("TELEGRAM_BOT_TOKEN"), "Telegram Bot Token from @BotFather")
		controlURL     = flag.String("control-url", "http://127.0.0.1:8080", "AstraVPN Control Plane base URL")
		adminPass      = flag.String("admin-pass", "admin", "Control Plane admin password to obtain API bearer token")
		apkDownloadURL = flag.String("apk-url", "https://github.com/i2319043-cyber/Vpn/releases/latest", "Direct link to download AstraVPN Android APK")
	)
	flag.Parse()

	if strings.TrimSpace(*botToken) == "" {
		log.Fatal("TELEGRAM_BOT_TOKEN or --bot-token is required (get one from @BotFather)")
	}

	svc := &BotService{
		botToken:        strings.TrimSpace(*botToken),
		controlPlaneURL: strings.TrimRight(*controlURL, "/"),
		apkDownloadURL:  *apkDownloadURL,
		httpClient:      &http.Client{Timeout: 35 * time.Second},
	}

	if err := svc.authenticateAdmin(*adminPass); err != nil {
		log.Printf("Note: login skipped or auth-off mode (%v)", err)
	}

	log.Printf("AstraVPN Telegram Sales Bot started (Control Plane: %s)", svc.controlPlaneURL)
	stopCh := make(chan os.Signal, 1)
	signal.Notify(stopCh, syscall.SIGINT, syscall.SIGTERM)

	var offset int64
	for {
		select {
		case <-stopCh:
			log.Println("Stopping Telegram bot...")
			return
		default:
		}

		updates, err := svc.getUpdates(offset)
		if err != nil {
			log.Printf("getUpdates error: %v", err)
			time.Sleep(3 * time.Second)
			continue
		}
		for _, upd := range updates {
			offset = upd.UpdateID + 1
			go svc.handleUpdate(upd)
		}
	}
}

func (b *BotService) authenticateAdmin(password string) error {
	raw, _ := json.Marshal(map[string]string{"password": password})
	resp, err := b.httpClient.Post(b.controlPlaneURL+"/api/auth/login", "application/json", bytes.NewReader(raw))
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	var res struct {
		Token string `json:"token"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&res); err != nil {
		return err
	}
	b.adminToken = res.Token
	return nil
}

func (b *BotService) cpRequest(method, path string, body any) ([]byte, int, error) {
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, err := http.NewRequest(method, b.controlPlaneURL+path, rdr)
	if err != nil {
		return nil, 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	if b.adminToken != "" {
		req.Header.Set("Authorization", "Bearer "+b.adminToken)
	}
	resp, err := b.httpClient.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return out, resp.StatusCode, nil
}

func (b *BotService) getUpdates(offset int64) ([]tgUpdate, error) {
	u := fmt.Sprintf("https://api.telegram.org/bot%s/getUpdates?timeout=25&offset=%d", b.botToken, offset)
	resp, err := b.httpClient.Get(u)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	var parsed tgUpdateResponse
	if err := json.NewDecoder(resp.Body).Decode(&parsed); err != nil {
		return nil, err
	}
	return parsed.Result, nil
}

func (b *BotService) sendMessage(chatID int64, text string, keyboard [][]inlineButton) {
	payload := map[string]any{
		"chat_id":    chatID,
		"text":       text,
		"parse_mode": "HTML",
	}
	if len(keyboard) > 0 {
		payload["reply_markup"] = map[string]any{"inline_keyboard": keyboard}
	}
	raw, _ := json.Marshal(payload)
	_, _ = b.httpClient.Post(
		fmt.Sprintf("https://api.telegram.org/bot%s/sendMessage", b.botToken),
		"application/json",
		bytes.NewReader(raw),
	)
}

func (b *BotService) answerCallback(cbID, notice string) {
	raw, _ := json.Marshal(map[string]any{
		"callback_query_id": cbID,
		"text":              notice,
	})
	_, _ = b.httpClient.Post(
		fmt.Sprintf("https://api.telegram.org/bot%s/answerCallbackQuery", b.botToken),
		"application/json",
		bytes.NewReader(raw),
	)
}

func (b *BotService) mainMenuKeyboard() [][]inlineButton {
	return [][]inlineButton{
		{{Text: "🎁 Бесплатный тест (3 дня)", CallbackData: "trial"}},
		{{Text: "🔑 Моя подписка и ключ", CallbackData: "status"}},
		{
			{Text: "⚡ 1 мес — 249₽", CallbackData: "buy:pro_30d:yookassa"},
			{Text: "🔥 3 мес — 599₽", CallbackData: "buy:pro_90d:yookassa"},
		},
		{
			{Text: "💎 1 год — 1790₽", CallbackData: "buy:pro_365d:yookassa"},
			{Text: "🪙 Оплата USDT (CryptoBot)", CallbackData: "buy:pro_30d:cryptobot"},
		},
		{{Text: "📲 Скачать приложение Android (.APK)", URL: b.apkDownloadURL}},
	}
}

func (b *BotService) handleUpdate(upd tgUpdate) {
	if upd.Message != nil {
		chatID := upd.Message.Chat.ID
		welcome := "🛡 <b>AstraVPN — Быстрый VPN нового поколения</b>\n\n" +
			"• Собственный протокол с защитой от блокировок (UDP + TLS 443 Fallback)\n" +
			"• Высокая скорость YouTube 4K, Instagram, игр и звонков\n" +
			"• Раздельное туннелирование (банки и такси работают без выключения VPN)\n\n" +
			"Выберите действие в меню ниже:"
		b.sendMessage(chatID, welcome, b.mainMenuKeyboard())
		return
	}

	if upd.CallbackQuery != nil {
		cb := upd.CallbackQuery
		chatID := cb.Message.Chat.ID
		user := cb.From

		switch {
		case cb.Data == "trial":
			b.answerCallback(cb.ID, "Активируем пробный доступ...")
			raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/trial", map[string]any{
				"telegram_user_id": user.ID,
				"username":         user.Username,
				"display_name":     user.FirstName,
			})
			if err != nil || (code != http.StatusCreated && code != http.StatusOK) {
				var errObj struct {
					Error string `json:"error"`
				}
				_ = json.Unmarshal(raw, &errObj)
				b.sendMessage(chatID, "ℹ️ "+nonEmptyStr(errObj.Error, "Пробный период недоступен"), b.mainMenuKeyboard())
				return
			}
			var res struct {
				Peer struct {
					SubscriptionToken string `json:"subscription_token"`
					AssignedIP        string `json:"assigned_ip"`
				} `json:"peer"`
			}
			_ = json.Unmarshal(raw, &res)
			msg := fmt.Sprintf(
				"✅ <b>Пробная подписка активирована на 3 дня!</b>\n\n"+
					"Ваш код для входа в Android-приложении:\n<code>%s</code>\n\n"+
					"1. Скачайте приложение AstraVPN\n"+
					"2. Вставьте этот код (или отсканируйте QR в кабинете)\n"+
					"3. Нажмите <b>ПУСК</b>!",
				res.Peer.SubscriptionToken,
			)
			b.sendMessage(chatID, msg, b.mainMenuKeyboard())

		case cb.Data == "status":
			b.answerCallback(cb.ID, "Проверяем статус...")
			raw, _, err := b.cpRequest(http.MethodGet, fmt.Sprintf("/api/billing/v1/user?telegram_id=%d", user.ID), nil)
			if err != nil {
				b.sendMessage(chatID, "Ошибка связи с сервером.", nil)
				return
			}
			var st struct {
				HasSub bool `json:"has_subscription"`
				Peer   struct {
					SubscriptionToken string  `json:"subscription_token"`
					Allowed           bool    `json:"allowed"`
					AssignedIP        string  `json:"assigned_ip"`
					ExpiresAt         *string `json:"expires_at"`
				} `json:"peer"`
			}
			_ = json.Unmarshal(raw, &st)
			if !st.HasSub {
				b.sendMessage(chatID, "У вас пока нет активной подписки. Нажмите <b>🎁 Бесплатный тест</b> или выберите тариф:", b.mainMenuKeyboard())
				return
			}
			statusEmoji := "🟢 Активна"
			if !st.Peer.Allowed {
				statusEmoji = "🔴 Приостановлена / Истекла"
			}
			msg := fmt.Sprintf(
				"👤 <b>Ваша подписка AstraVPN</b>\n"+
					"Статус: %s\n"+
					"Виртуальный IP: <code>%s</code>\n\n"+
					"Код подключения:\n<code>%s</code>",
				statusEmoji, st.Peer.AssignedIP, st.Peer.SubscriptionToken,
			)
			b.sendMessage(chatID, msg, b.mainMenuKeyboard())

		case strings.HasPrefix(cb.Data, "buy:"):
			parts := strings.Split(cb.Data, ":")
			if len(parts) != 3 {
				return
			}
			planID, provider := parts[1], parts[2]
			b.answerCallback(cb.ID, "Формируем счёт на оплату...")
			raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/orders", map[string]any{
				"telegram_user_id": user.ID,
				"username":         user.Username,
				"display_name":     user.FirstName,
				"plan_id":          planID,
				"provider":         provider,
			})
			if err != nil || code != http.StatusCreated {
				b.sendMessage(chatID, "Не удалось создать заказ.", nil)
				return
			}
			var ordRes struct {
				Order struct {
					ID       string  `json:"id"`
					PlanName string  `json:"plan_name"`
					Amount   float64 `json:"amount"`
					Currency string  `json:"currency"`
					Provider string  `json:"provider"`
				} `json:"order"`
			}
			_ = json.Unmarshal(raw, &ordRes)
			msg := fmt.Sprintf(
				"💳 <b>Счёт сформирован</b>\n\n"+
					"Тариф: <b>%s</b>\n"+
					"Сумма: <b>%.2f %s</b> (%s)\n"+
					"Номер заказа: <code>%s</code>\n\n"+
					"После поступления вебхука оплаты подписка продлится автоматически, и бот пришлёт ваш ключ!",
				ordRes.Order.PlanName, ordRes.Order.Amount, ordRes.Order.Currency, ordRes.Order.Provider, ordRes.Order.ID,
			)
			b.sendMessage(chatID, msg, b.mainMenuKeyboard())
		}
	}
}

func nonEmptyStr(s, fallback string) string {
	if strings.TrimSpace(s) != "" {
		return s
	}
	return fallback
}
