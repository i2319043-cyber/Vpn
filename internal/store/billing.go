package store

import (
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
)

// FindPlan returns a TariffPlan by ID.
func FindPlan(planID string) (TariffPlan, bool) {
	for _, pl := range DefaultTariffPlans() {
		if pl.ID == planID {
			return pl, true
		}
	}
	return TariffPlan{}, false
}

// GetPeerByTelegramID looks up an existing user subscription linked to a Telegram account.
func (s *Store) GetPeerByTelegramID(telegramID int64) (*Peer, bool) {
	if telegramID == 0 {
		return nil, false
	}
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.byTelegramID[telegramID]
	if !ok {
		return nil, false
	}
	cp := *p
	return &cp, true
}

// ActivateTelegramTrial provisions a 3-day free trial subscription for a Telegram user (once per Telegram ID).
func (s *Store) ActivateTelegramTrial(telegramID int64, username string, displayName string) (*Peer, *PaymentOrder, error) {
	if telegramID == 0 {
		return nil, nil, errors.New("telegram_user_id is required")
	}

	s.mu.RLock()
	existing, exists := s.byTelegramID[telegramID]
	s.mu.RUnlock()

	if exists && existing.TrialUsed {
		return nil, nil, ErrTrialAlreadyUsed
	}

	trialPlan, _ := FindPlan("trial_3d")

	if !exists {
		name := strings.TrimSpace(displayName)
		if name == "" && username != "" {
			name = "@" + strings.TrimPrefix(username, "@")
		}
		if name == "" {
			name = fmt.Sprintf("TG-%d", telegramID)
		}
		created, err := s.CreatePeer(CreatePeerRequest{
			Name:           name,
			Note:           fmt.Sprintf("Telegram @%s (ID %d)", strings.TrimPrefix(username, "@"), telegramID),
			TrafficLimitGB: trialPlan.TrafficLimitGB,
			ExpiresInDays:  trialPlan.Days,
		})
		if err != nil {
			return nil, nil, err
		}
		existing = created
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	p := s.peers[existing.ID]
	p.TelegramUserID = telegramID
	p.TelegramUsername = strings.TrimPrefix(username, "@")
	p.TrialUsed = true
	p.Enabled = true
	if p.ExpiresAt == nil || time.Now().After(*p.ExpiresAt) {
		exp := time.Now().UTC().Add(time.Duration(trialPlan.Days) * 24 * time.Hour)
		p.ExpiresAt = &exp
	}

	ordTok, _ := crypto.GenerateTokenBase64(8)
	now := time.Now().UTC()
	order := &PaymentOrder{
		ID:                "ord_" + ordTok,
		TelegramUserID:    telegramID,
		TelegramUsername:  p.TelegramUsername,
		PeerID:            p.ID,
		SubscriptionToken: p.SubscriptionToken,
		PlanID:            trialPlan.ID,
		PlanName:          trialPlan.Name,
		Provider:          "trial",
		Amount:            0,
		Currency:          "RUB",
		Days:              trialPlan.Days,
		Status:            "paid",
		CreatedAt:         now,
		PaidAt:            &now,
	}
	s.orders[order.ID] = order
	s.rebuildIndexesLocked()
	if err := s.saveLocked(); err != nil {
		return nil, nil, err
	}

	cpPeer := *p
	cpOrd := *order
	return &cpPeer, &cpOrd, nil
}

// CreatePaymentOrder creates a pending payment invoice (YooKassa, CryptoBot, or Telegram Stars).
func (s *Store) CreatePaymentOrder(telegramID int64, username string, displayName string, planID string, provider string) (*PaymentOrder, error) {
	plan, ok := FindPlan(planID)
	if !ok || plan.IsTrial {
		return nil, errors.New("некорректный платный тариф")
	}

	// Ensure peer record exists for this Telegram user (inactive until paid if brand-new)
	s.mu.RLock()
	existing, exists := s.byTelegramID[telegramID]
	s.mu.RUnlock()

	if !exists {
		name := strings.TrimSpace(displayName)
		if name == "" && username != "" {
			name = "@" + strings.TrimPrefix(username, "@")
		}
		if name == "" {
			name = fmt.Sprintf("TG-%d", telegramID)
		}
		created, err := s.CreatePeer(CreatePeerRequest{
			Name:           name,
			Note:           fmt.Sprintf("Telegram @%s (ID %d)", strings.TrimPrefix(username, "@"), telegramID),
			TrafficLimitGB: plan.TrafficLimitGB,
			ExpiresInDays:  0,
		})
		if err != nil {
			return nil, err
		}
		s.mu.Lock()
		if p, ok := s.peers[created.ID]; ok {
			p.TelegramUserID = telegramID
			p.TelegramUsername = strings.TrimPrefix(username, "@")
			p.Enabled = false // Activated automatically once webhook confirms payment
			s.rebuildIndexesLocked()
			_ = s.saveLocked()
			cp := *p
			existing = &cp
		}
		s.mu.Unlock()
	}

	amount := float64(plan.PriceRUB)
	currency := "RUB"
	switch provider {
	case "cryptobot":
		amount = plan.PriceUSDT
		currency = "USDT"
	case "tg_stars":
		amount = float64(plan.PriceStars)
		currency = "XTR"
	default:
		provider = "yookassa"
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	ordTok, err := crypto.GenerateTokenBase64(9)
	if err != nil {
		return nil, err
	}
	order := &PaymentOrder{
		ID:                "ord_" + ordTok,
		TelegramUserID:    telegramID,
		TelegramUsername:  strings.TrimPrefix(username, "@"),
		PeerID:            existing.ID,
		SubscriptionToken: existing.SubscriptionToken,
		PlanID:            plan.ID,
		PlanName:          plan.Name,
		Provider:          provider,
		Amount:            amount,
		Currency:          currency,
		Days:              plan.Days,
		Status:            "pending",
		CreatedAt:         time.Now().UTC(),
	}
	s.orders[order.ID] = order
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *order
	return &cp, nil
}

// CompletePaymentOrder marks an invoice as paid and extends/activates the user's VPN subscription.
// Idempotent: calling twice on an already paid order returns the peer and order without double-crediting.
func (s *Store) CompletePaymentOrder(orderID string) (*Peer, *PaymentOrder, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	ord, ok := s.orders[orderID]
	if !ok {
		return nil, nil, ErrOrderNotFound
	}
	p, ok := s.peers[ord.PeerID]
	if !ok {
		return nil, nil, ErrPeerNotFound
	}
	if ord.Status == "paid" {
		cpP, cpO := *p, *ord
		return &cpP, &cpO, nil
	}

	plan, found := FindPlan(ord.PlanID)
	if !found {
		return nil, nil, errors.New("plan definition missing")
	}

	now := time.Now().UTC()
	baseTime := now
	if p.ExpiresAt != nil && p.ExpiresAt.After(now) {
		baseTime = *p.ExpiresAt // Stack subscription days on top of remaining active time
	}
	newExp := baseTime.Add(time.Duration(plan.Days) * 24 * time.Hour)
	p.ExpiresAt = &newExp
	p.TrafficLimitGB = plan.TrafficLimitGB
	p.Enabled = true

	ord.Status = "paid"
	ord.PaidAt = &now
	ord.SubscriptionToken = p.SubscriptionToken

	if err := s.saveLocked(); err != nil {
		return nil, nil, err
	}
	cpP, cpO := *p, *ord
	return &cpP, &cpO, nil
}

// ListOrders returns recent payment orders sorted newest first, plus total revenue summary.
func (s *Store) ListOrders() ([]*PaymentOrder, float64) {
	s.mu.RLock()
	defer s.mu.RUnlock()

	out := make([]*PaymentOrder, 0, len(s.orders))
	var revenueRUBEquiv float64
	for _, o := range s.orders {
		cp := *o
		out = append(out, &cp)
		if o.Status == "paid" && o.Provider != "trial" {
			switch o.Currency {
			case "RUB":
				revenueRUBEquiv += o.Amount
			case "USDT":
				revenueRUBEquiv += o.Amount * 95.0
			case "XTR":
				revenueRUBEquiv += o.Amount * 1.9
			}
		}
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return out, revenueRUBEquiv
}
