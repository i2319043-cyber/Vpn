package store

import (
	"errors"
	"fmt"
	"math"
	"strings"
	"time"
)

// BillingPricing stores the monthly base prices and term discounts used to derive paid plans.
// Currency bases are separate because Stars and USDT are not RUB exchange-rate equivalents.
type BillingPricing struct {
	MonthlyPriceRUB           int     `json:"monthly_price_rub"`
	MonthlyPriceStars         int     `json:"monthly_price_stars"`
	MonthlyPriceUSDT          float64 `json:"monthly_price_usdt"`
	ThreeMonthDiscountPercent int     `json:"three_month_discount_percent"`
	AnnualDiscountPercent     int     `json:"annual_discount_percent"`
}

func DefaultBillingPricing() BillingPricing {
	return BillingPricing{
		MonthlyPriceRUB:           190,
		MonthlyPriceStars:         100,
		MonthlyPriceUSDT:          2.20,
		ThreeMonthDiscountPercent: 20,
		AnnualDiscountPercent:     30,
	}
}

func (p BillingPricing) Validate() error {
	if p.MonthlyPriceRUB < 1 || p.MonthlyPriceRUB > 1_000_000 {
		return errors.New("цена месяца в рублях должна быть от 1 до 1 000 000")
	}
	if p.MonthlyPriceStars < 1 || p.MonthlyPriceStars > 1_000_000 {
		return errors.New("цена месяца в Stars должна быть от 1 до 1 000 000")
	}
	if math.IsNaN(p.MonthlyPriceUSDT) || math.IsInf(p.MonthlyPriceUSDT, 0) || p.MonthlyPriceUSDT <= 0 || p.MonthlyPriceUSDT > 1_000_000 {
		return errors.New("цена месяца в USDT должна быть больше 0 и не превышать 1 000 000")
	}
	if math.Abs(math.Round(p.MonthlyPriceUSDT*100)/100-p.MonthlyPriceUSDT) > 0.000001 {
		return errors.New("цена месяца в USDT может содержать не более двух знаков после запятой")
	}
	if p.ThreeMonthDiscountPercent < 0 || p.ThreeMonthDiscountPercent > 90 {
		return errors.New("скидка за 3 месяца должна быть от 0 до 90 процентов")
	}
	if p.AnnualDiscountPercent < 0 || p.AnnualDiscountPercent > 90 {
		return errors.New("скидка за год должна быть от 0 до 90 процентов")
	}
	if discountedIntegerPrice(p.MonthlyPriceRUB, 3, p.ThreeMonthDiscountPercent) < 1 ||
		discountedIntegerPrice(p.MonthlyPriceStars, 3, p.ThreeMonthDiscountPercent) < 1 ||
		roundMoney(discountedFloatPrice(p.MonthlyPriceUSDT, 3, p.ThreeMonthDiscountPercent)) < 0.01 ||
		discountedIntegerPrice(p.MonthlyPriceRUB, 12, p.AnnualDiscountPercent) < 1 ||
		discountedIntegerPrice(p.MonthlyPriceStars, 12, p.AnnualDiscountPercent) < 1 ||
		roundMoney(discountedFloatPrice(p.MonthlyPriceUSDT, 12, p.AnnualDiscountPercent)) < 0.01 {
		return errors.New("скидка слишком большая для введённой месячной цены")
	}
	return nil
}

func (p BillingPricing) TariffPlans() []TariffPlan {
	if p.Validate() != nil {
		p = DefaultBillingPricing()
	}
	return []TariffPlan{
		{
			ID:             "trial_3d",
			Name:           "Бесплатный тест (3 дня)",
			Days:           3,
			TrafficLimitGB: 10,
			IsTrial:        true,
		},
		{
			ID:             "pro_30d",
			Name:           "Astra Pro — 1 месяц",
			Days:           30,
			TrafficLimitGB: 0,
			PriceRUB:       p.MonthlyPriceRUB,
			PriceStars:     p.MonthlyPriceStars,
			PriceUSDT:      roundMoney(p.MonthlyPriceUSDT),
		},
		{
			ID:             "pro_90d",
			Name:           fmt.Sprintf("Astra Pro — 3 месяца (-%d%%)", p.ThreeMonthDiscountPercent),
			Days:           90,
			TrafficLimitGB: 0,
			PriceRUB:       discountedIntegerPrice(p.MonthlyPriceRUB, 3, p.ThreeMonthDiscountPercent),
			PriceStars:     discountedIntegerPrice(p.MonthlyPriceStars, 3, p.ThreeMonthDiscountPercent),
			PriceUSDT:      roundMoney(discountedFloatPrice(p.MonthlyPriceUSDT, 3, p.ThreeMonthDiscountPercent)),
		},
		{
			ID:             "pro_365d",
			Name:           fmt.Sprintf("Astra Max — 1 год (-%d%%)", p.AnnualDiscountPercent),
			Days:           365,
			TrafficLimitGB: 0,
			PriceRUB:       discountedIntegerPrice(p.MonthlyPriceRUB, 12, p.AnnualDiscountPercent),
			PriceStars:     discountedIntegerPrice(p.MonthlyPriceStars, 12, p.AnnualDiscountPercent),
			PriceUSDT:      roundMoney(discountedFloatPrice(p.MonthlyPriceUSDT, 12, p.AnnualDiscountPercent)),
		},
	}
}

func discountedIntegerPrice(monthly, months, discountPercent int) int {
	return int(math.Round(float64(monthly*months) * float64(100-discountPercent) / 100))
}

func discountedFloatPrice(monthly float64, months, discountPercent int) float64 {
	return monthly * float64(months) * float64(100-discountPercent) / 100
}

func roundMoney(amount float64) float64 {
	return math.Round(amount*100) / 100
}

// BankTransferSettings describes an operator-configured, manually reviewed bank transfer option.
// It is disabled by default and intentionally contains no default country, currency, account,
// or QR data: an operator must supply their own verified payment instructions before enabling it.
type BankTransferSettings struct {
	Enabled        bool               `json:"enabled"`
	Country        string             `json:"country"`
	Currency       string             `json:"currency"`
	BankName       string             `json:"bank_name"`
	Recipient      string             `json:"recipient"`
	AccountDetails string             `json:"account_details"`
	Instructions   string             `json:"instructions"`
	QRPayload      string             `json:"qr_payload,omitempty"`
	Prices         map[string]float64 `json:"prices"`
}

// Clone returns an independent copy so callers cannot mutate persisted price settings.
func (b BankTransferSettings) Clone() BankTransferSettings {
	if b.Prices != nil {
		prices := make(map[string]float64, len(b.Prices))
		for id, amount := range b.Prices {
			prices[id] = amount
		}
		b.Prices = prices
	}
	return b
}

// Validate checks all supplied values and, when enabled, requires complete bank details and an
// explicit price in the chosen currency for each paid tariff.
func (b BankTransferSettings) Validate() error {
	for name, value := range map[string]string{
		"страна":     b.Country,
		"банк":       b.BankName,
		"получатель": b.Recipient,
		"реквизиты":  b.AccountDetails,
		"инструкция": b.Instructions,
		"QR":         b.QRPayload,
	} {
		maxLength := 1024
		if name == "QR" {
			maxLength = 4096
		}
		if len(value) > maxLength {
			return fmt.Errorf("поле %s слишком длинное", name)
		}
	}

	currency := strings.TrimSpace(b.Currency)
	if currency != "" {
		if len(currency) != 3 || currency != strings.ToUpper(currency) {
			return errors.New("код валюты должен содержать три заглавные латинские буквы, например код ISO 4217")
		}
		for _, ch := range currency {
			if ch < 'A' || ch > 'Z' {
				return errors.New("код валюты должен содержать три заглавные латинские буквы, например код ISO 4217")
			}
		}
	}

	allowedPlans := map[string]bool{"pro_30d": true, "pro_90d": true, "pro_365d": true}
	for id, amount := range b.Prices {
		if !allowedPlans[id] {
			return fmt.Errorf("неизвестный тариф для перевода: %s", id)
		}
		if math.IsNaN(amount) || math.IsInf(amount, 0) || amount < 0 || amount > 1_000_000_000 {
			return fmt.Errorf("цена банковского перевода для %s должна быть от 0 до 1 000 000 000", id)
		}
	}
	if !b.Enabled {
		return nil
	}
	if strings.TrimSpace(b.Country) == "" {
		return errors.New("укажите фактическую страну банковского счёта")
	}
	if strings.TrimSpace(b.AccountDetails) == "" && strings.TrimSpace(b.QRPayload) == "" {
		return errors.New("укажите банковские реквизиты или данные QR-кода для перевода")
	}
	if len(b.Country)+len(b.BankName)+len(b.Recipient)+len(b.AccountDetails)+len(b.Instructions) > 3000 {
		return errors.New("совокупная длина данных для покупателя не должна превышать 3000 байт")
	}
	if currency == "" {
		return errors.New("укажите валюту банковского перевода")
	}
	for _, id := range []string{"pro_30d", "pro_90d", "pro_365d"} {
		amount, ok := b.Prices[id]
		if !ok || math.IsNaN(amount) || math.IsInf(amount, 0) || amount <= 0 {
			return fmt.Errorf("укажите положительную цену банковского перевода для тарифа %s", id)
		}
	}
	return nil
}

// TariffPlan defines a commercial subscription tier sold via Telegram Bot or Payment Gateways.
type TariffPlan struct {
	ID             string  `json:"id"`
	Name           string  `json:"name"`
	Days           int     `json:"days"`
	TrafficLimitGB float64 `json:"traffic_limit_gb"` // 0 = unlimited
	PriceRUB       int     `json:"price_rub"`
	PriceStars     int     `json:"price_stars"`
	PriceUSDT      float64 `json:"price_usdt"`
	IsTrial        bool    `json:"is_trial"`
}

// BankTransferPaymentDetails snapshots the bank destination shown to the customer when their
// order is created, so later settings edits do not silently redirect an already-issued order.
type BankTransferPaymentDetails struct {
	Country        string `json:"country"`
	Currency       string `json:"currency"`
	BankName       string `json:"bank_name"`
	Recipient      string `json:"recipient"`
	AccountDetails string `json:"account_details"`
	Instructions   string `json:"instructions,omitempty"`
	QRPayload      string `json:"qr_payload,omitempty"`
}

// PaymentOrder tracks a Telegram Bot order paid through an automatic gateway or manual bank transfer.
type PaymentOrder struct {
	ID                 string                      `json:"id"`
	TelegramUserID     int64                       `json:"telegram_user_id"`
	TelegramUsername   string                      `json:"telegram_username"`
	PeerID             string                      `json:"peer_id"`
	SubscriptionToken  string                      `json:"subscription_token,omitempty"`
	PlanID             string                      `json:"plan_id"`
	PlanName           string                      `json:"plan_name"`
	Provider           string                      `json:"provider"` // "trial", "yookassa", "cryptobot", "tg_stars", "bank_transfer"
	Amount             float64                     `json:"amount"`
	Currency           string                      `json:"currency"` // "RUB", "XTR", "USDT", or the configured bank-transfer currency
	Days               int                         `json:"days"`
	Status             string                      `json:"status"` // "pending", "awaiting_review", "paid", "canceled"
	CreatedAt          time.Time                   `json:"created_at"`
	TransferReportedAt *time.Time                  `json:"transfer_reported_at,omitempty"`
	AccessGrantedAt    *time.Time                  `json:"access_granted_at,omitempty"`
	PaidAt             *time.Time                  `json:"paid_at,omitempty"`
	BankTransfer       *BankTransferPaymentDetails `json:"bank_transfer,omitempty"`
}

// PromoCode defines a discount or bonus-days coupon managed from the Admin Panel.
type PromoCode struct {
	ID              string    `json:"id"`
	Code            string    `json:"code"`             // Uppercase code, e.g. "START50"
	BonusDays       int       `json:"bonus_days"`       // Free extra days granted when redeemed
	DiscountPercent int       `json:"discount_percent"` // 0..100 discount on paid plans
	MaxUses         int       `json:"max_uses"`         // 0 = unlimited
	UsedCount       int       `json:"used_count"`
	RedeemedPeerIDs []string  `json:"redeemed_peer_ids,omitempty"`
	Active          bool      `json:"active"`
	CreatedAt       time.Time `json:"created_at"`
}

// BroadcastTask represents a Telegram announcement queued from the Admin Panel to all Telegram bot subscribers.
type BroadcastTask struct {
	ID              string     `json:"id"`
	Message         string     `json:"message"`
	TargetPeerCount int        `json:"target_peer_count"`
	SentCount       int        `json:"sent_count"`
	Status          string     `json:"status"` // "pending", "sent"
	CreatedAt       time.Time  `json:"created_at"`
	CompletedAt     *time.Time `json:"completed_at,omitempty"`
}

// DefaultTariffPlans returns the default VPN monetization tiers.
func DefaultTariffPlans() []TariffPlan {
	return DefaultBillingPricing().TariffPlans()
}
