package main

import (
	"bytes"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"mime/multipart"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

// Telegram Bot API structures used by the sales bot (Telegram Stars, YooKassa, Crypto Pay, and manual bank transfers).
type tgUpdateResponse struct {
	OK     bool       `json:"ok"`
	Result []tgUpdate `json:"result"`
}

type tgUpdate struct {
	UpdateID         int64               `json:"update_id"`
	Message          *tgMessage          `json:"message,omitempty"`
	CallbackQuery    *tgCallbackQuery    `json:"callback_query,omitempty"`
	PreCheckoutQuery *tgPreCheckoutQuery `json:"pre_checkout_query,omitempty"`
}

type tgUser struct {
	ID        int64  `json:"id"`
	FirstName string `json:"first_name"`
	Username  string `json:"username"`
}

type tgChat struct {
	ID int64 `json:"id"`
}

type tgSuccessfulPayment struct {
	Currency                string `json:"currency"`
	TotalAmount             int    `json:"total_amount"`
	InvoicePayload          string `json:"invoice_payload"`
	TelegramPaymentChargeID string `json:"telegram_payment_charge_id"`
}

type tgMessage struct {
	MessageID         int64                `json:"message_id"`
	From              tgUser               `json:"from"`
	Chat              tgChat               `json:"chat"`
	Text              string               `json:"text"`
	SuccessfulPayment *tgSuccessfulPayment `json:"successful_payment,omitempty"`
}

type tgCallbackQuery struct {
	ID      string     `json:"id"`
	From    tgUser     `json:"from"`
	Message *tgMessage `json:"message"`
	Data    string     `json:"data"`
}

type tgPreCheckoutQuery struct {
	ID             string `json:"id"`
	From           tgUser `json:"from"`
	Currency       string `json:"currency"`
	TotalAmount    int    `json:"total_amount"`
	InvoicePayload string `json:"invoice_payload"`
}

type inlineButton struct {
	Text         string `json:"text"`
	CallbackData string `json:"callback_data,omitempty"`
	URL          string `json:"url,omitempty"`
}

type botTariffPlan struct {
	ID         string  `json:"id"`
	Name       string  `json:"name"`
	Days       int     `json:"days"`
	PriceRUB   int     `json:"price_rub"`
	PriceStars int     `json:"price_stars"`
	PriceUSDT  float64 `json:"price_usdt"`
	IsTrial    bool    `json:"is_trial"`
}

type botBankTransferSettings struct {
	Enabled        bool               `json:"enabled"`
	Country        string             `json:"country"`
	Currency       string             `json:"currency"`
	BankName       string             `json:"bank_name"`
	Recipient      string             `json:"recipient"`
	AccountDetails string             `json:"account_details"`
	Instructions   string             `json:"instructions"`
	QRPayload      string             `json:"qr_payload"`
	Prices         map[string]float64 `json:"prices"`
}

type botBankTransferOrderDetails struct {
	Country        string `json:"country"`
	Currency       string `json:"currency"`
	BankName       string `json:"bank_name"`
	Recipient      string `json:"recipient"`
	AccountDetails string `json:"account_details"`
	Instructions   string `json:"instructions"`
	QRPayload      string `json:"qr_payload"`
}

type BotService struct {
	botToken             string
	controlPlaneURL      string
	adminToken           string
	publicURL            string
	apkDownloadURL       string
	yookassaShopID       string
	yookassaSecret       string
	yookassaAPIBaseURL   string
	cryptobotToken       string
	botUsername          string
	httpClient           *http.Client
	pricingMu            sync.RWMutex
	tariffPlans          []botTariffPlan
	bankTransferSettings botBankTransferSettings
}

// connectPageURL builds the one-tap activation link that opens the app with the key pre-filled.
func (b *BotService) connectPageURL(subToken string) string {
	base := strings.TrimRight(b.publicBaseURL(), "/")
	if base == "" || strings.TrimSpace(subToken) == "" {
		return ""
	}
	return base + "/connect/" + subToken
}

// publicBaseURL is the externally reachable Control Plane origin (never 127.0.0.1 on production).
func (b *BotService) publicBaseURL() string {
	if v := strings.TrimSpace(b.publicURL); v != "" {
		return v
	}
	return b.controlPlaneURL
}

// keyDelivery renders the key block plus a keyboard whose first row is a one-tap
// «Открыть AstraVPN» button (deep link `astravpn://connect?...` handled by the app).
func (b *BotService) keyDelivery(subToken string) (string, [][]inlineButton) {
	kb := b.mainMenuKeyboard()
	link := b.connectPageURL(subToken)
	text := fmt.Sprintf("Код подключения:\n<code>%s</code>", subToken)
	if link != "" {
		text = fmt.Sprintf(
			"🔑 Ключ: <code>%s</code>\n\nНажмите «Открыть AstraVPN» — сервер и ключ подставятся автоматически.",
			subToken,
		)
		kb = append([][]inlineButton{
			{{Text: "🚀 Открыть AstraVPN", URL: link}},
			{{Text: "📲 Скачать приложение", URL: b.apkDownloadURL}},
		}, kb...)
	}
	return text, kb
}

func main() {
	cryptoPayAPIToken := strings.TrimSpace(os.Getenv("CRYPTO_PAY_API_TOKEN"))
	if cryptoPayAPIToken == "" {
		// Keep reading the legacy bot-only variable; production webhook verification still
		// requires CRYPTO_PAY_API_TOKEN in the Control Plane's separate server environment.
		cryptoPayAPIToken = strings.TrimSpace(os.Getenv("CRYPTOBOT_API_TOKEN"))
	}
	var (
		botToken       = flag.String("bot-token", os.Getenv("TELEGRAM_BOT_TOKEN"), "Telegram Bot Token from @BotFather")
		controlURL     = flag.String("control-url", "http://127.0.0.1:8080", "AstraVPN Control Plane base URL")
		adminPass      = flag.String("admin-pass", os.Getenv("ADMIN_PASSWORD"), "Control Plane admin password (or set ADMIN_PASSWORD)")
		publicURL      = flag.String("public-url", os.Getenv("ASTRAVPN_PUBLIC_URL"), "Public HTTPS origin of the Control Plane (used for 1-tap connect links)")
		apkDownloadURL = flag.String("apk-url", os.Getenv("ASTRAVPN_APK_URL"), "Direct link to download AstraVPN Android APK (defaults to <public-url>/download/AstraVPN.apk)")
		yooShopID      = flag.String("yookassa-shop-id", os.Getenv("YOOKASSA_SHOP_ID"), "YooKassa Shop ID for real RUB checkout links")
		yooSecret      = flag.String("yookassa-secret", os.Getenv("YOOKASSA_SECRET_KEY"), "YooKassa Secret Key")
		cryptoToken    = flag.String("cryptobot-token", cryptoPayAPIToken, "Crypto Pay API token for real USDT invoices")
	)
	flag.Parse()
	if strings.TrimSpace(*adminPass) == "" {
		log.Fatal("Set the Control Plane password with --admin-pass or ADMIN_PASSWORD")
	}

	if strings.TrimSpace(*botToken) == "" {
		log.Fatal("TELEGRAM_BOT_TOKEN or --bot-token is required (get one from @BotFather)")
	}

	apkURL := strings.TrimSpace(*apkDownloadURL)
	if strings.TrimSpace(*publicURL) != "" {
		apkURL = strings.TrimRight(strings.TrimSpace(*publicURL), "/") + "/download/AstraVPN.apk"
	}
	if apkURL == "" {
		apkURL = strings.TrimRight(*controlURL, "/") + "/download/AstraVPN.apk"
	}

	svc := &BotService{
		botToken:        strings.TrimSpace(*botToken),
		controlPlaneURL: strings.TrimRight(*controlURL, "/"),
		publicURL:       strings.TrimRight(strings.TrimSpace(*publicURL), "/"),
		apkDownloadURL:  apkURL,
		yookassaShopID:  strings.TrimSpace(*yooShopID),
		yookassaSecret:  strings.TrimSpace(*yooSecret),
		cryptobotToken:  strings.TrimSpace(*cryptoToken),
		httpClient:      &http.Client{Timeout: 35 * time.Second},
	}

	if err := svc.authenticateAdmin(*adminPass); err != nil {
		log.Printf("Note: login skipped or auth-off mode (%v)", err)
	}
	svc.fetchBotIdentity()

	log.Printf("AstraVPN Telegram Sales Bot started (@%s -> Control Plane: %s)", svc.botUsername, svc.controlPlaneURL)
	stopCh := make(chan os.Signal, 1)
	signal.Notify(stopCh, syscall.SIGINT, syscall.SIGTERM)
	shutdownCh := make(chan struct{})

	go svc.pollBroadcastQueue(shutdownCh)
	go svc.pollBillingPlans(shutdownCh)

	var offset int64
	for {
		select {
		case <-stopCh:
			close(shutdownCh)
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

func (b *BotService) fetchBotIdentity() {
	resp, err := b.httpClient.Get(fmt.Sprintf("https://api.telegram.org/bot%s/getMe", b.botToken))
	if err != nil {
		return
	}
	defer resp.Body.Close()
	var me struct {
		Result struct {
			Username string `json:"username"`
		} `json:"result"`
	}
	if json.NewDecoder(resp.Body).Decode(&me) == nil {
		b.botUsername = me.Result.Username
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
	return b.cpRequestContext(context.Background(), method, path, body)
}

func (b *BotService) cpRequestContext(ctx context.Context, method, path string, body any) ([]byte, int, error) {
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, b.controlPlaneURL+path, rdr)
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

func (b *BotService) cancelPaymentOrder(orderID string) error {
	_, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/orders/"+orderID+"/cancel", nil)
	if err != nil {
		return err
	}
	if code != http.StatusOK {
		return fmt.Errorf("cancel order returned HTTP %d", code)
	}
	return nil
}

func (b *BotService) notifyInvoiceFailure(chatID int64, orderID, provider string, invoiceErr error, keyboard [][]inlineButton) {
	if invoiceErr != nil {
		log.Printf("Could not confirm %s invoice creation for order %s: %v", provider, orderID, invoiceErr)
	}
	// A timeout or malformed response does not prove that the provider rejected the request:
	// it may have created a payable invoice before the connection failed. Keep the order pending
	// so a verified webhook can still grant access if payment actually completes.
	b.sendMessage(chatID, fmt.Sprintf(
		"⚠️ Не удалось подтвердить создание счёта. Заказ %s оставлен в ожидании проверки; не оплачивайте его без рабочей ссылки. Если списание уже произошло, обратитесь в поддержку и укажите номер заказа.",
		orderID,
	), keyboard)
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
	b.sendMessageWithParseMode(chatID, text, keyboard, "HTML")
}

func (b *BotService) sendPlainMessage(chatID int64, text string, keyboard [][]inlineButton) {
	b.sendMessageWithParseMode(chatID, text, keyboard, "")
}

func (b *BotService) sendMessageWithParseMode(chatID int64, text string, keyboard [][]inlineButton, parseMode string) {
	payload := map[string]any{
		"chat_id": chatID,
		"text":    text,
	}
	if parseMode != "" {
		payload["parse_mode"] = parseMode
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

// sendStarsInvoice sends a native 1-tap Telegram Stars (XTR) invoice directly inside the Telegram chat.
// Works out of the box with any @BotFather bot without needing external merchant accounts!
func (b *BotService) sendStarsInvoice(chatID int64, orderID, planName string, starsAmount int) error {
	payload := map[string]any{
		"chat_id":        chatID,
		"title":          planName,
		"description":    "Безлимитный высокоскоростной доступ AstraVPN (до 3 устройств, обход блокировок UDP + TLS 1.3)",
		"payload":        orderID,
		"provider_token": "", // Empty string is required by Telegram API for Telegram Stars (XTR)
		"currency":       "XTR",
		"prices": []map[string]any{
			{"label": planName, "amount": starsAmount},
		},
	}
	raw, _ := json.Marshal(payload)
	resp, err := b.httpClient.Post(
		fmt.Sprintf("https://api.telegram.org/bot%s/sendInvoice", b.botToken),
		"application/json",
		bytes.NewReader(raw),
	)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	var res struct {
		OK          bool   `json:"ok"`
		Description string `json:"description"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&res)
	if !res.OK {
		return fmt.Errorf("sendInvoice: %s", res.Description)
	}
	return nil
}

func (b *BotService) sendBankTransferQR(chatID int64, orderID, payload string) error {
	pngBytes, err := qrcode.Encode(payload, qrcode.Medium, 320)
	if err != nil {
		return fmt.Errorf("encode bank-transfer QR: %w", err)
	}
	var form bytes.Buffer
	writer := multipart.NewWriter(&form)
	if err := writer.WriteField("chat_id", fmt.Sprintf("%d", chatID)); err != nil {
		return err
	}
	if err := writer.WriteField("caption", "QR для банковского перевода по заказу "+orderID); err != nil {
		return err
	}
	photo, err := writer.CreateFormFile("photo", "bank-transfer.png")
	if err != nil {
		return err
	}
	if _, err := photo.Write(pngBytes); err != nil {
		return err
	}
	if err := writer.Close(); err != nil {
		return err
	}

	req, err := http.NewRequest(http.MethodPost,
		fmt.Sprintf("https://api.telegram.org/bot%s/sendPhoto", b.botToken), &form)
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", writer.FormDataContentType())
	resp, err := b.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	var result struct {
		OK          bool   `json:"ok"`
		Description string `json:"description"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&result); err != nil {
		return err
	}
	if resp.StatusCode < http.StatusOK || resp.StatusCode >= http.StatusMultipleChoices || !result.OK {
		return fmt.Errorf("Telegram sendPhoto failed: %s (HTTP %d)", result.Description, resp.StatusCode)
	}
	return nil
}

func (b *BotService) answerPreCheckoutQuery(queryID string, ok bool, errMsg string) {
	payload := map[string]any{
		"pre_checkout_query_id": queryID,
		"ok":                    ok,
	}
	if !ok {
		payload["error_message"] = errMsg
	}
	raw, _ := json.Marshal(payload)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost,
		fmt.Sprintf("https://api.telegram.org/bot%s/answerPreCheckoutQuery", b.botToken), bytes.NewReader(raw))
	if err != nil {
		log.Printf("Could not prepare Stars pre-checkout answer: %v", err)
		return
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := b.httpClient.Do(req)
	if err != nil {
		log.Printf("Could not send Stars pre-checkout answer: %v", err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		log.Printf("Telegram rejected Stars pre-checkout answer: HTTP %d", resp.StatusCode)
	}
}

// createYooKassaPayment calls the real YooKassa API v3 (`POST https://api.yookassa.ru/v3/payments`)
// when YOOKASSA_SHOP_ID and YOOKASSA_SECRET_KEY are configured.
func (b *BotService) createYooKassaPayment(orderID, planName string, amountRUB float64) (string, error) {
	if !b.yooKassaConfigured() {
		return "", fmt.Errorf("YooKassa credentials (shop ID and secret key) are required")
	}
	if strings.TrimSpace(orderID) == "" || amountRUB <= 0 {
		return "", fmt.Errorf("invalid YooKassa order details")
	}
	returnURL := strings.TrimRight(strings.TrimSpace(b.publicBaseURL()), "/")
	if username := strings.TrimSpace(b.botUsername); username != "" {
		returnURL = "https://t.me/" + username
	}
	parsedReturnURL, err := url.Parse(returnURL)
	if err != nil || !strings.EqualFold(parsedReturnURL.Scheme, "https") || parsedReturnURL.Hostname() == "" || parsedReturnURL.User != nil {
		return "", fmt.Errorf("a valid HTTPS YooKassa return URL is not configured")
	}
	bodyMap := map[string]any{
		"amount": map[string]string{
			"value":    fmt.Sprintf("%.2f", amountRUB),
			"currency": "RUB",
		},
		"capture":             true,
		"payment_method_data": map[string]string{"type": "bank_card"},
		"description":         fmt.Sprintf("AstraVPN — %s (%s)", planName, orderID),
		"confirmation": map[string]string{
			"type":       "redirect",
			"return_url": returnURL,
		},
		"metadata": map[string]string{
			"order_id": orderID,
		},
	}
	raw, err := json.Marshal(bodyMap)
	if err != nil {
		return "", err
	}
	apiBaseURL := strings.TrimRight(strings.TrimSpace(b.yookassaAPIBaseURL), "/")
	if apiBaseURL == "" {
		apiBaseURL = "https://api.yookassa.ru/v3"
	}
	req, err := http.NewRequest(http.MethodPost, apiBaseURL+"/payments", bytes.NewReader(raw))
	if err != nil {
		return "", err
	}
	req.SetBasicAuth(b.yookassaShopID, b.yookassaSecret)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Idempotence-Key", orderID)

	client := b.httpClient
	if client == nil {
		client = &http.Client{Timeout: 15 * time.Second}
	}
	resp, err := client.Do(req)
	if err != nil {
		return "", fmt.Errorf("YooKassa payment request failed: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < http.StatusOK || resp.StatusCode >= http.StatusMultipleChoices {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return "", fmt.Errorf("YooKassa payment API returned HTTP %d", resp.StatusCode)
	}
	var parsed struct {
		ID           string `json:"id"`
		Status       string `json:"status"`
		Confirmation struct {
			ConfirmationURL string `json:"confirmation_url"`
		} `json:"confirmation"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&parsed); err != nil {
		return "", fmt.Errorf("invalid YooKassa payment response: %w", err)
	}
	if parsed.ID == "" || parsed.Status != "pending" {
		return "", fmt.Errorf("YooKassa did not return a pending payment")
	}
	confirmationURL := strings.TrimSpace(parsed.Confirmation.ConfirmationURL)
	parsedURL, err := url.Parse(confirmationURL)
	if err != nil || !strings.EqualFold(parsedURL.Scheme, "https") || parsedURL.Hostname() == "" || parsedURL.User != nil {
		return "", fmt.Errorf("YooKassa response did not include a valid HTTPS confirmation URL")
	}
	return confirmationURL, nil
}

// createCryptoBotInvoice calls the real @CryptoBot Crypto Pay API (`POST https://pay.crypt.bot/api/createInvoice`)
// when the server-side Crypto Pay API token is configured.
func (b *BotService) createCryptoBotInvoice(orderID, planName string, amountUSDT float64) (string, error) {
	if strings.TrimSpace(b.cryptobotToken) == "" {
		return "", fmt.Errorf("Crypto Pay API token is not configured")
	}
	bodyMap := map[string]any{
		"currency_type": "crypto",
		"asset":         "USDT",
		"amount":        fmt.Sprintf("%.2f", amountUSDT),
		"description":   fmt.Sprintf("AstraVPN — %s", planName),
		"payload":       orderID,
	}
	raw, _ := json.Marshal(bodyMap)
	req, err := http.NewRequest(http.MethodPost, "https://pay.crypt.bot/api/createInvoice", bytes.NewReader(raw))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Crypto-Pay-API-Token", b.cryptobotToken)

	resp, err := b.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < http.StatusOK || resp.StatusCode >= http.StatusMultipleChoices {
		return "", fmt.Errorf("Crypto Pay createInvoice returned HTTP %d", resp.StatusCode)
	}
	var parsed struct {
		OK     bool `json:"ok"`
		Result struct {
			BotInvoiceURL string `json:"bot_invoice_url"`
			PayURL        string `json:"pay_url"`
		} `json:"result"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&parsed); err != nil {
		return "", fmt.Errorf("decode Crypto Pay invoice response: %w", err)
	}
	if !parsed.OK {
		return "", fmt.Errorf("Crypto Pay rejected invoice creation")
	}
	invoiceURL := strings.TrimSpace(parsed.Result.BotInvoiceURL)
	if invoiceURL == "" {
		invoiceURL = strings.TrimSpace(parsed.Result.PayURL)
	}
	if invoiceURL == "" {
		return "", fmt.Errorf("Crypto Pay created no payment URL")
	}
	parsedURL, err := url.ParseRequestURI(invoiceURL)
	if err != nil || parsedURL.Scheme != "https" || parsedURL.Host == "" {
		return "", fmt.Errorf("Crypto Pay returned an invalid payment URL")
	}
	return invoiceURL, nil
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

func defaultBotTariffPlans() []botTariffPlan {
	return []botTariffPlan{
		{ID: "trial_3d", Name: "Бесплатный тест (3 дня)", Days: 3, IsTrial: true},
		{ID: "pro_30d", Name: "Astra Pro — 1 месяц", Days: 30, PriceRUB: 190, PriceStars: 100, PriceUSDT: 2.20},
		{ID: "pro_90d", Name: "Astra Pro — 3 месяца (-20%)", Days: 90, PriceRUB: 456, PriceStars: 240, PriceUSDT: 5.28},
		{ID: "pro_365d", Name: "Astra Max — 1 год (-30%)", Days: 365, PriceRUB: 1596, PriceStars: 840, PriceUSDT: 18.48},
	}
}

func (b *BotService) currentTariffPlans() []botTariffPlan {
	b.pricingMu.RLock()
	plans := append([]botTariffPlan(nil), b.tariffPlans...)
	b.pricingMu.RUnlock()
	if len(plans) == 0 {
		return defaultBotTariffPlans()
	}
	return plans
}

func (b *BotService) currentBankTransferSettings() botBankTransferSettings {
	b.pricingMu.RLock()
	settings := b.bankTransferSettings
	if settings.Prices != nil {
		prices := make(map[string]float64, len(settings.Prices))
		for id, amount := range settings.Prices {
			prices[id] = amount
		}
		settings.Prices = prices
	}
	b.pricingMu.RUnlock()
	return settings
}

func (b *BotService) refreshBankTransferSettings() {
	raw, code, err := b.cpRequest(http.MethodGet, "/api/billing/v1/bank-transfer", nil)
	if err != nil || code != http.StatusOK {
		return
	}
	var payload struct {
		BankTransfer botBankTransferSettings `json:"bank_transfer"`
	}
	if err := json.Unmarshal(raw, &payload); err != nil {
		return
	}
	settings := payload.BankTransfer
	if settings.Enabled {
		if strings.TrimSpace(settings.Country) == "" || strings.TrimSpace(settings.Currency) == "" ||
			(strings.TrimSpace(settings.AccountDetails) == "" && strings.TrimSpace(settings.QRPayload) == "") {
			settings.Enabled = false
		}
		for _, id := range []string{"pro_30d", "pro_90d", "pro_365d"} {
			if settings.Prices[id] <= 0 {
				settings.Enabled = false
			}
		}
	}
	b.pricingMu.Lock()
	b.bankTransferSettings = settings
	b.pricingMu.Unlock()
}

func (b *BotService) pollBillingPlans(stopCh <-chan struct{}) {
	b.refreshBillingPlans()
	ticker := time.NewTicker(20 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-stopCh:
			return
		case <-ticker.C:
			b.refreshBillingPlans()
		}
	}
}

func (b *BotService) refreshBillingPlans() {
	defer b.refreshBankTransferSettings()
	url := strings.TrimRight(b.controlPlaneURL, "/") + "/api/billing/v1/plans"
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return
	}
	resp, err := b.httpClient.Do(req)
	if err != nil {
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return
	}
	var payload struct {
		Plans []botTariffPlan `json:"plans"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&payload); err != nil {
		return
	}
	available := make(map[string]bool, len(payload.Plans))
	for _, plan := range payload.Plans {
		if plan.ID != "" {
			available[plan.ID] = true
		}
	}
	for _, id := range []string{"pro_30d", "pro_90d", "pro_365d"} {
		if !available[id] {
			return
		}
	}
	b.pricingMu.Lock()
	b.tariffPlans = append([]botTariffPlan(nil), payload.Plans...)
	b.pricingMu.Unlock()
}

func planByID(plans []botTariffPlan, id string) botTariffPlan {
	for _, plan := range plans {
		if plan.ID == id {
			return plan
		}
	}
	for _, plan := range defaultBotTariffPlans() {
		if plan.ID == id {
			return plan
		}
	}
	return botTariffPlan{ID: id}
}

func formatUSDTAmount(amount float64) string {
	return strings.TrimRight(strings.TrimRight(fmt.Sprintf("%.2f", amount), "0"), ".")
}

func formatStarsAmount(amount int) string {
	absAmount := amount
	if absAmount < 0 {
		absAmount = -absAmount
	}
	lastTwo := absAmount % 100
	unit := "звёзд"
	if lastTwo < 11 || lastTwo > 14 {
		switch absAmount % 10 {
		case 1:
			unit = "звезда"
		case 2, 3, 4:
			unit = "звезды"
		}
	}
	return fmt.Sprintf("%d %s", amount, unit)
}

func (b *BotService) yooKassaConfigured() bool {
	return strings.TrimSpace(b.yookassaShopID) != "" && strings.TrimSpace(b.yookassaSecret) != ""
}

func (b *BotService) mainMenuKeyboard() [][]inlineButton {
	plans := b.currentTariffPlans()
	month := planByID(plans, "pro_30d")
	quarter := planByID(plans, "pro_90d")
	year := planByID(plans, "pro_365d")
	keyboard := [][]inlineButton{
		{{Text: "🎁 Бесплатный тест (3 дня)", CallbackData: "trial"}},
		{
			{Text: "🔑 Моя подписка", CallbackData: "status"},
			{Text: "📱 Сбросить устройства", CallbackData: "reset_devices"},
		},
		{
			{Text: fmt.Sprintf("⭐ 1 мес (%s)", formatStarsAmount(month.PriceStars)), CallbackData: "buy:pro_30d:tg_stars"},
			{Text: fmt.Sprintf("⭐ 3 мес (%s)", formatStarsAmount(quarter.PriceStars)), CallbackData: "buy:pro_90d:tg_stars"},
		},
		{{Text: fmt.Sprintf("⭐ 1 год (%s)", formatStarsAmount(year.PriceStars)), CallbackData: "buy:pro_365d:tg_stars"}},
		{{Text: fmt.Sprintf("🪙 1 мес — %s USDT", formatUSDTAmount(month.PriceUSDT)), CallbackData: "buy:pro_30d:cryptobot"}},
		{
			{Text: fmt.Sprintf("🪙 3 мес — %s USDT", formatUSDTAmount(quarter.PriceUSDT)), CallbackData: "buy:pro_90d:cryptobot"},
			{Text: fmt.Sprintf("🪙 1 год — %s USDT", formatUSDTAmount(year.PriceUSDT)), CallbackData: "buy:pro_365d:cryptobot"},
		},
	}
	if b.yooKassaConfigured() {
		keyboard = append(keyboard,
			[]inlineButton{
				{Text: fmt.Sprintf("💳 Карта · 1 мес · %d ₽", month.PriceRUB), CallbackData: "buy:pro_30d:yookassa"},
				{Text: fmt.Sprintf("💳 Карта · 3 мес · %d ₽", quarter.PriceRUB), CallbackData: "buy:pro_90d:yookassa"},
			},
			[]inlineButton{{Text: fmt.Sprintf("💳 Карта · 1 год · %d ₽", year.PriceRUB), CallbackData: "buy:pro_365d:yookassa"}},
		)
	}
	bank := b.currentBankTransferSettings()
	if bank.Enabled {
		keyboard = append(keyboard,
			[]inlineButton{
				{Text: fmt.Sprintf("🏦 Перевод · 1 мес · %s %s", formatBankAmount(bank.Prices["pro_30d"]), bank.Currency), CallbackData: "buy:pro_30d:bank_transfer"},
				{Text: fmt.Sprintf("🏦 Перевод · 3 мес · %s %s", formatBankAmount(bank.Prices["pro_90d"]), bank.Currency), CallbackData: "buy:pro_90d:bank_transfer"},
			},
			[]inlineButton{{Text: fmt.Sprintf("🏦 Перевод · 1 год · %s %s", formatBankAmount(bank.Prices["pro_365d"]), bank.Currency), CallbackData: "buy:pro_365d:bank_transfer"}},
		)
	}
	keyboard = append(keyboard, []inlineButton{{Text: "📲 Скачать приложение Android (.APK)", URL: b.apkDownloadURL}})
	return keyboard
}

func formatBankAmount(amount float64) string {
	return strconv.FormatFloat(amount, 'f', -1, 64)
}

func (b *BotService) handleUpdate(upd tgUpdate) {
	// Telegram requires a pre-checkout answer within 10 seconds. Validate the pending order
	// against the sender, currency and amount before allowing Telegram to charge them.
	if q := upd.PreCheckoutQuery; q != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
		_, code, err := b.cpRequestContext(ctx, http.MethodPost, "/api/billing/v1/stars/pre-checkout", map[string]any{
			"order_id": q.InvoicePayload, "telegram_user_id": q.From.ID,
			"currency": q.Currency, "total_amount": q.TotalAmount,
		})
		cancel()
		ok := err == nil && code == http.StatusOK
		b.answerPreCheckoutQuery(q.ID, ok, "Не удалось проверить заказ. Создайте новый счёт или обратитесь в поддержку.")
		return
	}

	// 2. Fulfill completed Telegram Stars payment automatically
	if upd.Message != nil && upd.Message.SuccessfulPayment != nil {
		sp := upd.Message.SuccessfulPayment
		chatID := upd.Message.Chat.ID
		raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/webhook/tg_stars", map[string]any{
			"order_id":         sp.InvoicePayload,
			"external_id":      sp.TelegramPaymentChargeID,
			"telegram_user_id": upd.Message.From.ID,
			"currency":         sp.Currency,
			"total_amount":     sp.TotalAmount,
		})
		if err != nil || code != http.StatusOK {
			b.sendMessage(chatID, "⚠️ Оплата получена, но возникла задержка активации. Напишите в поддержку.", b.mainMenuKeyboard())
			return
		}
		var paidRes struct {
			SubscriptionToken string `json:"subscription_token"`
			Peer              struct {
				SubscriptionToken string `json:"subscription_token"`
			} `json:"peer"`
		}
		_ = json.Unmarshal(raw, &paidRes)
		subscriptionToken := paidRes.SubscriptionToken
		if subscriptionToken == "" {
			subscriptionToken = paidRes.Peer.SubscriptionToken
		}
		keyText, keyKb := b.keyDelivery(subscriptionToken)
		msg := "🎉 <b>Оплата звёздами Telegram прошла успешно!</b>\n\n" +
			"Ваша подписка активирована/продлена.\n" + keyText
		b.sendMessage(chatID, msg, keyKb)
		return
	}

	if upd.Message != nil {
		chatID := upd.Message.Chat.ID
		txt := strings.TrimSpace(upd.Message.Text)
		if strings.HasPrefix(strings.ToLower(txt), "/promo ") {
			promoCode := strings.TrimSpace(txt[7:])
			raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/promo/redeem", map[string]any{
				"telegram_user_id": upd.Message.From.ID,
				"username":         upd.Message.From.Username,
				"display_name":     upd.Message.From.FirstName,
				"code":             promoCode,
			})
			if err != nil || code != http.StatusOK {
				var errObj struct {
					Error string `json:"error"`
				}
				_ = json.Unmarshal(raw, &errObj)
				b.sendMessage(chatID, "⚠️ "+nonEmptyStr(errObj.Error, "Не удалось применить промокод"), b.mainMenuKeyboard())
				return
			}
			var res struct {
				Peer struct {
					SubscriptionToken string `json:"subscription_token"`
				} `json:"peer"`
				Promo struct {
					Code      string `json:"code"`
					BonusDays int    `json:"bonus_days"`
				} `json:"promo"`
			}
			_ = json.Unmarshal(raw, &res)
			keyText, keyKb := b.keyDelivery(res.Peer.SubscriptionToken)
			b.sendMessage(chatID, fmt.Sprintf(
				"🎁 <b>Промокод %s активирован!</b>\nНачислено бонусных дней: <b>+%d дн.</b>\n\n%s",
				res.Promo.Code, res.Promo.BonusDays, keyText,
			), keyKb)
			return
		}

		welcome := "🛡 <b>AstraVPN — Кибер-защита нового поколения</b>\n\n" +
			"• Протокол с автообходом блокировок (UDP + TLS 1.3 Stealth)\n" +
			"• YouTube 4K, Instagram, звонки и игры на максимальной скорости\n" +
			"• Банки, такси и Госуслуги работают напрямую без выключения VPN\n" +
			"• До 3 устройств одновременно на одной подписке\n" +
			"• Промокод можно ввести командой <code>/promo КОД</code>\n\n" +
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
					"Ваш код для входа в приложении:\n<code>%s</code>\n\n"+
					"1. Скачайте приложение AstraVPN по кнопке ниже\n"+
					"2. Вставьте код во вкладке «Профиль»\n"+
					"3. Нажмите сферу <b>ПУСК</b>!",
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
					SubscriptionToken string `json:"subscription_token"`
					Allowed           bool   `json:"allowed"`
					AssignedIP        string `json:"assigned_ip"`
					DevicesUsed       int    `json:"devices_used"`
					MaxDevices        int    `json:"max_devices"`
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
			keyText, keyKb := b.keyDelivery(st.Peer.SubscriptionToken)
			msg := fmt.Sprintf(
				"👤 <b>Ваша подписка AstraVPN</b>\n"+
					"Статус: %s\n"+
					"Устройств привязано: <b>%d из %d</b>\n"+
					"Туннельный IP: <code>%s</code>\n\n%s",
				statusEmoji, st.Peer.DevicesUsed, st.Peer.MaxDevices, st.Peer.AssignedIP, keyText,
			)
			b.sendMessage(chatID, msg, keyKb)

		case cb.Data == "reset_devices":
			b.answerCallback(cb.ID, "Отвязываем старые устройства...")
			raw, _, err := b.cpRequest(http.MethodGet, fmt.Sprintf("/api/billing/v1/user?telegram_id=%d", user.ID), nil)
			if err != nil {
				return
			}
			var st struct {
				HasSub bool `json:"has_subscription"`
				Peer   struct {
					SubscriptionToken string `json:"subscription_token"`
				} `json:"peer"`
			}
			_ = json.Unmarshal(raw, &st)
			if !st.HasSub || st.Peer.SubscriptionToken == "" {
				b.sendMessage(chatID, "Подписка не найдена.", b.mainMenuKeyboard())
				return
			}
			_, _, _ = b.cpRequest(http.MethodPost, fmt.Sprintf("/api/client/v1/subscription/%s/devices/reset", st.Peer.SubscriptionToken), map[string]any{})
			b.sendMessage(chatID, "✅ <b>Все привязанные смартфоны успешно сброшены!</b>\nТеперь вы можете войти на новых устройствах.", b.mainMenuKeyboard())

		case strings.HasPrefix(cb.Data, "transfer_sent:"):
			orderID := strings.TrimSpace(strings.TrimPrefix(cb.Data, "transfer_sent:"))
			if orderID == "" {
				return
			}
			b.answerCallback(cb.ID, "Отправляем заказ на проверку...")
			raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/orders/"+orderID+"/transfer-submitted", map[string]any{
				"telegram_user_id": user.ID,
			})
			if err != nil || code != http.StatusOK {
				var errObj struct {
					Error string `json:"error"`
				}
				_ = json.Unmarshal(raw, &errObj)
				b.sendMessage(chatID, "⚠️ "+nonEmptyStr(errObj.Error, "Не удалось отправить заказ на проверку. Проверьте актуальный статус заказа или обратитесь в поддержку."), nil)
				return
			}
			var result struct {
				Order struct {
					Status            string `json:"status"`
					SubscriptionToken string `json:"subscription_token"`
				} `json:"order"`
			}
			_ = json.Unmarshal(raw, &result)
			if result.Order.Status != "awaiting_review" {
				b.sendMessage(chatID, "⚠️ Заказ не перешёл в ожидаемое состояние проверки. Проверьте его актуальный статус или обратитесь в поддержку.", nil)
				return
			}
			if result.Order.SubscriptionToken == "" {
				b.sendMessage(chatID, "⚠️ Не удалось получить ключ. Обратитесь в поддержку.", b.mainMenuKeyboard())
				return
			}
			keyText, keyboard := b.keyDelivery(result.Order.SubscriptionToken)
			b.sendMessage(chatID, "🔑 Доступ по тарифу предоставлен сразу. Платёж находится на проверке и пока не подтверждён. Если деньги не поступят, ваш аккаунт может быть заблокирован администратором.\n\n"+keyText, keyboard)

		case strings.HasPrefix(cb.Data, "buy:"):
			parts := strings.Split(cb.Data, ":")
			if len(parts) != 3 {
				return
			}
			planID, provider := parts[1], parts[2]
			// Old Telegram messages retain their buttons after the menu changes.
			if provider == "yookassa" && !b.yooKassaConfigured() {
				b.answerCallback(cb.ID, "Оплата картой временно недоступна")
				b.sendMessage(chatID, "⚠️ Оплата YooKassa не настроена. Заказ и платёж не созданы.", b.mainMenuKeyboard())
				return
			}
			if provider == "cryptobot" && strings.TrimSpace(b.cryptobotToken) == "" {
				b.answerCallback(cb.ID, "Crypto Pay пока не настроен")
				b.sendMessage(chatID, "⚠️ Оплата в USDT временно недоступна: Crypto Pay не настроен. Заказ и счёт не созданы — попробуйте позже.", b.mainMenuKeyboard())
				return
			}
			b.answerCallback(cb.ID, "Формируем счёт на оплату...")
			raw, code, err := b.cpRequest(http.MethodPost, "/api/billing/v1/orders", map[string]any{
				"telegram_user_id": user.ID,
				"username":         user.Username,
				"display_name":     user.FirstName,
				"plan_id":          planID,
				"provider":         provider,
			})
			if err != nil || code != http.StatusCreated {
				var errObj struct {
					Error string `json:"error"`
				}
				_ = json.Unmarshal(raw, &errObj)
				b.sendMessage(chatID, "⚠️ "+nonEmptyStr(errObj.Error, "Не удалось создать заказ. Проверьте настройки способа оплаты и попробуйте позже."), b.mainMenuKeyboard())
				return
			}
			var ordRes struct {
				Order struct {
					ID           string                       `json:"id"`
					PlanName     string                       `json:"plan_name"`
					Amount       float64                      `json:"amount"`
					Currency     string                       `json:"currency"`
					Provider     string                       `json:"provider"`
					BankTransfer *botBankTransferOrderDetails `json:"bank_transfer,omitempty"`
				} `json:"order"`
			}
			_ = json.Unmarshal(raw, &ordRes)
			ord := ordRes.Order

			// Native Telegram Stars 1-tap invoice!
			if provider == "tg_stars" {
				if err := b.sendStarsInvoice(chatID, ord.ID, ord.PlanName, int(ord.Amount)); err != nil {
					b.notifyInvoiceFailure(chatID, ord.ID, provider, err, b.mainMenuKeyboard())
				}
				return
			}

			if provider == "bank_transfer" {
				if ord.BankTransfer == nil || (strings.TrimSpace(ord.BankTransfer.AccountDetails) == "" && strings.TrimSpace(ord.BankTransfer.QRPayload) == "") {
					if err := b.cancelPaymentOrder(ord.ID); err != nil {
						log.Printf("Could not cancel bank-transfer order %s with missing payment details: %v", ord.ID, err)
					}
					b.sendMessage(chatID, "⚠️ Не удалось загрузить банковские реквизиты. Заказ не оплачен; попробуйте позже.", b.mainMenuKeyboard())
					return
				}
				details := ord.BankTransfer
				instructions := strings.TrimSpace(details.Instructions)
				if instructions == "" {
					instructions = "Если банк позволяет, укажите номер заказа в назначении перевода."
				}
				messageLines := []string{
					"🏦 БАНКОВСКИЙ ПЕРЕВОД — ЗАКАЗ",
					"",
					fmt.Sprintf("Тариф: %s", ord.PlanName),
					fmt.Sprintf("Сумма: %s %s", formatBankAmount(ord.Amount), ord.Currency),
					fmt.Sprintf("Заказ: %s", ord.ID),
				}
				if details.Country != "" {
					messageLines = append(messageLines, "Страна: "+details.Country)
				}
				if details.BankName != "" {
					messageLines = append(messageLines, "Банк: "+details.BankName)
				}
				if details.Recipient != "" {
					messageLines = append(messageLines, "Получатель: "+details.Recipient)
				}
				if strings.TrimSpace(details.AccountDetails) != "" {
					messageLines = append(messageLines, "Реквизиты:", details.AccountDetails)
				} else {
					messageLines = append(messageLines, "Для перевода используйте QR-код ниже.")
				}
				messageLines = append(messageLines, "", instructions, "",
					"После нажатия «Я перевёл» вы сразу получите доступ по тарифу, а платёж будет проверен администратором. Если деньги не поступят, аккаунт может быть заблокирован.")
				msg := strings.Join(messageLines, "\n")
				keyboard := [][]inlineButton{{{Text: "Я перевёл", CallbackData: "transfer_sent:" + ord.ID}}}
				b.sendPlainMessage(chatID, msg, keyboard)
				if strings.TrimSpace(details.QRPayload) != "" {
					if err := b.sendBankTransferQR(chatID, ord.ID, details.QRPayload); err != nil {
						log.Printf("Could not send bank-transfer QR for order %s: %v", ord.ID, err)
					}
				}
				return
			}

			// An external checkout is not considered ready until the provider returns a usable URL.
			var payURL string
			var invoiceErr error
			switch provider {
			case "yookassa":
				payURL, invoiceErr = b.createYooKassaPayment(ord.ID, ord.PlanName, ord.Amount)
			case "cryptobot":
				payURL, invoiceErr = b.createCryptoBotInvoice(ord.ID, ord.PlanName, ord.Amount)
			default:
				invoiceErr = fmt.Errorf("unsupported payment provider")
			}
			if invoiceErr != nil || strings.TrimSpace(payURL) == "" {
				b.notifyInvoiceFailure(chatID, ord.ID, provider, invoiceErr, b.mainMenuKeyboard())
				return
			}

			kb := b.mainMenuKeyboard()
			kb = append([][]inlineButton{
				{{Text: fmt.Sprintf("💳 Перейти к оплате (%.2f %s)", ord.Amount, ord.Currency), URL: payURL}},
			}, kb...)

			msg := fmt.Sprintf(
				"💳 <b>Счёт сформирован</b>\n\n"+
					"Тариф: <b>%s</b>\n"+
					"Сумма: <b>%.2f %s</b>\n"+
					"Номер заказа: <code>%s</code>\n\n"+
					"Сразу после оплаты подписка активируется автоматически!",
				ord.PlanName, ord.Amount, ord.Currency, ord.ID,
			)
			b.sendMessage(chatID, msg, kb)
		}
	}
}

func (b *BotService) pollBroadcastQueue(stopCh <-chan struct{}) {
	ticker := time.NewTicker(6 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-stopCh:
			return
		case <-ticker.C:
			raw, code, err := b.cpRequest(http.MethodPost, "/api/broadcasts/claim", nil)
			if err != nil || code != http.StatusOK {
				continue
			}
			var res struct {
				Broadcast *struct {
					ID      string `json:"id"`
					Message string `json:"message"`
				} `json:"broadcast"`
				TelegramIDs []int64 `json:"telegram_ids"`
			}
			if json.Unmarshal(raw, &res) == nil && res.Broadcast != nil && len(res.TelegramIDs) > 0 {
				log.Printf("Sending admin broadcast %s to %d Telegram users", res.Broadcast.ID, len(res.TelegramIDs))
				for _, tgID := range res.TelegramIDs {
					b.sendMessage(tgID, "📢 <b>Объявление AstraVPN</b>\n\n"+res.Broadcast.Message, b.mainMenuKeyboard())
					time.Sleep(50 * time.Millisecond)
				}
			}
		}
	}
}

func nonEmptyStr(s, fallback string) string {
	if strings.TrimSpace(s) != "" {
		return s
	}
	return fallback
}
