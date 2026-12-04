package store

import "time"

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

// PaymentOrder tracks an invoice/payment from Telegram Bot, YooKassa, CryptoBot, or Telegram Stars.
type PaymentOrder struct {
	ID                string     `json:"id"`
	TelegramUserID    int64      `json:"telegram_user_id"`
	TelegramUsername  string     `json:"telegram_username"`
	PeerID            string     `json:"peer_id"`
	SubscriptionToken string     `json:"subscription_token,omitempty"`
	PlanID            string     `json:"plan_id"`
	PlanName          string     `json:"plan_name"`
	Provider          string     `json:"provider"` // "trial", "yookassa", "cryptobot", "tg_stars"
	Amount            float64    `json:"amount"`
	Currency          string     `json:"currency"` // "RUB", "XTR", "USDT"
	Days              int        `json:"days"`
	Status            string     `json:"status"` // "pending", "paid", "canceled"
	CreatedAt         time.Time  `json:"created_at"`
	PaidAt            *time.Time `json:"paid_at,omitempty"`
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

// DefaultTariffPlans returns standard VPN monetization tiers.
func DefaultTariffPlans() []TariffPlan {
	return []TariffPlan{
		{
			ID:             "trial_3d",
			Name:           "Бесплатный тест (3 дня)",
			Days:           3,
			TrafficLimitGB: 10,
			PriceRUB:       0,
			PriceStars:     0,
			PriceUSDT:      0,
			IsTrial:        true,
		},
		{
			ID:             "pro_30d",
			Name:           "Astra Pro — 1 месяц",
			Days:           30,
			TrafficLimitGB: 0,
			PriceRUB:       249,
			PriceStars:     130,
			PriceUSDT:      2.9,
		},
		{
			ID:             "pro_90d",
			Name:           "Astra Pro — 3 месяца (-20%)",
			Days:           90,
			TrafficLimitGB: 0,
			PriceRUB:       599,
			PriceStars:     310,
			PriceUSDT:      6.9,
		},
		{
			ID:             "pro_365d",
			Name:           "Astra Max — 1 год (-40%)",
			Days:           365,
			TrafficLimitGB: 0,
			PriceRUB:       1790,
			PriceStars:     920,
			PriceUSDT:      19.9,
		},
	}
}
