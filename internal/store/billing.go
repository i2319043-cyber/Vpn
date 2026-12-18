package store

import (
	"encoding/json"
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

func (s *Store) GetBillingPricing() BillingPricing {
	s.mu.RLock()
	pricing := s.settings.BillingPricing
	s.mu.RUnlock()
	if pricing.Validate() != nil {
		return DefaultBillingPricing()
	}
	return pricing
}

func (s *Store) GetTariffPlans() []TariffPlan {
	return s.GetBillingPricing().TariffPlans()
}

func (s *Store) GetTariffPlan(planID string) (TariffPlan, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.findTariffPlanLocked(planID)
}

func (s *Store) findTariffPlanLocked(planID string) (TariffPlan, bool) {
	pricing := s.settings.BillingPricing
	if pricing.Validate() != nil {
		pricing = DefaultBillingPricing()
	}
	for _, plan := range pricing.TariffPlans() {
		if plan.ID == planID {
			return plan, true
		}
	}
	return TariffPlan{}, false
}

func (s *Store) UpdateBillingPricing(pricing BillingPricing) error {
	if err := pricing.Validate(); err != nil {
		return err
	}
	pricing.MonthlyPriceUSDT = roundMoney(pricing.MonthlyPriceUSDT)

	s.mu.Lock()
	defer s.mu.Unlock()
	previous := s.settings.BillingPricing
	s.settings.BillingPricing = pricing
	if err := s.saveLocked(); err != nil {
		s.settings.BillingPricing = previous
		return err
	}
	return nil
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
	p.PlanID = trialPlan.ID
	p.PlanName = trialPlan.Name
	p.PlanIsTrial = true
	if p.TrafficPeriodStart == nil {
		now := time.Now().UTC()
		p.TrafficPeriodStart = &now
	}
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

// CreatePaymentOrder creates a pending payment order (YooKassa, Crypto Pay, or Telegram Stars).
func (s *Store) CreatePaymentOrder(telegramID int64, username string, displayName string, planID string, provider string) (*PaymentOrder, error) {
	plan, ok := s.GetTariffPlan(planID)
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

// GetPaymentOrder returns a copy of an order by ID.
func (s *Store) GetPaymentOrder(orderID string) (*PaymentOrder, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	ord, ok := s.orders[orderID]
	if !ok {
		return nil, ErrOrderNotFound
	}
	cp := *ord
	return &cp, nil
}

// CancelPaymentOrder cancels an invoice that failed to be created. Repeated cancellation is safe;
// a paid order cannot be canceled.
func (s *Store) CancelPaymentOrder(orderID string) (*PaymentOrder, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	ord, ok := s.orders[orderID]
	if !ok {
		return nil, ErrOrderNotFound
	}
	if ord.Status == "paid" {
		return nil, ErrOrderNotPending
	}
	if ord.Status == "canceled" {
		cp := *ord
		return &cp, nil
	}
	if ord.Status != "pending" {
		return nil, ErrOrderNotPending
	}

	previousStatus := ord.Status
	ord.Status = "canceled"
	if err := s.saveLocked(); err != nil {
		ord.Status = previousStatus
		s.dirty = true
		return nil, err
	}
	cp := *ord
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
	if ord.Status != "pending" {
		return nil, nil, ErrOrderNotPending
	}

	plan, found := s.findTariffPlanLocked(ord.PlanID)
	if !found {
		return nil, nil, errors.New("plan definition missing")
	}

	previousPeer := *p
	previousOrder := *ord
	now := time.Now().UTC()
	baseTime := now
	if p.ExpiresAt != nil && p.ExpiresAt.After(now) {
		baseTime = *p.ExpiresAt // Stack subscription days on top of remaining active time
	}
	newExp := baseTime.Add(time.Duration(plan.Days) * 24 * time.Hour)
	p.ExpiresAt = &newExp
	p.TrafficLimitGB = plan.TrafficLimitGB
	p.Enabled = true
	p.PlanID = plan.ID
	p.PlanName = plan.Name
	p.PlanIsTrial = plan.IsTrial
	// A paid upgrade starts a clean quota window — the customer should not inherit
	// the trial's spent gigabytes on the first day of the new plan.
	if !plan.IsTrial {
		p.TrafficPeriodStart = &now
		p.BytesRx = 0
		p.BytesTx = 0
	}

	ord.Status = "paid"
	ord.PaidAt = &now
	ord.SubscriptionToken = p.SubscriptionToken

	if err := s.saveLocked(); err != nil {
		*p = previousPeer
		*ord = previousOrder
		s.dirty = true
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

// --- Promo Codes, Telegram Broadcasts & Full Backup Snapshot ---

// CreatePromoRequest defines parameters to issue a marketing promo code.
type CreatePromoRequest struct {
	Code            string `json:"code"`
	BonusDays       int    `json:"bonus_days"`
	DiscountPercent int    `json:"discount_percent"`
	MaxUses         int    `json:"max_uses"`
}

// CreatePromoCode creates a new promo code (uppercase).
func (s *Store) CreatePromoCode(req CreatePromoRequest) (*PromoCode, error) {
	code := strings.ToUpper(strings.TrimSpace(req.Code))
	if code == "" {
		return nil, errors.New("укажите код промокода")
	}
	if req.BonusDays <= 0 && req.DiscountPercent <= 0 {
		return nil, errors.New("укажите бонусные дни или процент скидки")
	}
	if req.DiscountPercent > 100 {
		req.DiscountPercent = 100
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	for _, existing := range s.promos {
		if existing.Code == code {
			return nil, errors.New("такой промокод уже существует")
		}
	}

	idTok, err := crypto.GenerateTokenBase64(6)
	if err != nil {
		return nil, err
	}
	pr := &PromoCode{
		ID:              "prm_" + idTok,
		Code:            code,
		BonusDays:       req.BonusDays,
		DiscountPercent: req.DiscountPercent,
		MaxUses:         req.MaxUses,
		Active:          true,
		CreatedAt:       time.Now().UTC(),
	}
	s.promos[pr.ID] = pr
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *pr
	return &cp, nil
}

// ListPromoCodes returns all promo codes newest first.
func (s *Store) ListPromoCodes() []*PromoCode {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*PromoCode, 0, len(s.promos))
	for _, pr := range s.promos {
		cp := *pr
		out = append(out, &cp)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return out
}

// DeletePromoCode removes a promo code by ID.
func (s *Store) DeletePromoCode(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.promos[id]; !ok {
		return errors.New("promo code not found")
	}
	delete(s.promos, id)
	return s.saveLocked()
}

// RedeemPromoCode applies bonus days to a Telegram user's subscription once per peer.
func (s *Store) RedeemPromoCode(telegramID int64, username, displayName, rawCode string) (*Peer, *PromoCode, error) {
	code := strings.ToUpper(strings.TrimSpace(rawCode))
	if code == "" {
		return nil, nil, errors.New("пустой промокод")
	}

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
			Name:          name,
			Note:          fmt.Sprintf("Telegram @%s (ID %d)", strings.TrimPrefix(username, "@"), telegramID),
			ExpiresInDays: 0,
		})
		if err != nil {
			return nil, nil, err
		}
		s.mu.Lock()
		if p, ok := s.peers[created.ID]; ok {
			p.TelegramUserID = telegramID
			p.TelegramUsername = strings.TrimPrefix(username, "@")
			s.rebuildIndexesLocked()
			_ = s.saveLocked()
		}
		s.mu.Unlock()
		existing = created
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	var matched *PromoCode
	for _, pr := range s.promos {
		if pr.Code == code {
			matched = pr
			break
		}
	}
	if matched == nil || !matched.Active {
		return nil, nil, errors.New("промокод не найден или завершён")
	}
	if matched.MaxUses > 0 && matched.UsedCount >= matched.MaxUses {
		return nil, nil, errors.New("лимит активаций этого промокода исчерпан")
	}

	p := s.peers[existing.ID]
	for _, pid := range matched.RedeemedPeerIDs {
		if pid == p.ID {
			return nil, nil, errors.New("вы уже активировали этот промокод")
		}
	}

	if matched.BonusDays > 0 {
		now := time.Now().UTC()
		base := now
		if p.ExpiresAt != nil && p.ExpiresAt.After(now) {
			base = *p.ExpiresAt
		}
		exp := base.Add(time.Duration(matched.BonusDays) * 24 * time.Hour)
		p.ExpiresAt = &exp
		p.Enabled = true
	}

	matched.UsedCount++
	matched.RedeemedPeerIDs = append(matched.RedeemedPeerIDs, p.ID)
	if err := s.saveLocked(); err != nil {
		return nil, nil, err
	}
	cpP := *p
	cpPr := *matched
	return &cpP, &cpPr, nil
}

// CreateBroadcastTask queues a broadcast announcement to all Telegram-linked peers.
func (s *Store) CreateBroadcastTask(message string) (*BroadcastTask, []int64, error) {
	msg := strings.TrimSpace(message)
	if msg == "" {
		return nil, nil, errors.New("текст рассылки не может быть пустым")
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	var tgIDs []int64
	seen := make(map[int64]bool)
	for _, p := range s.peers {
		if p.TelegramUserID != 0 && !seen[p.TelegramUserID] {
			seen[p.TelegramUserID] = true
			tgIDs = append(tgIDs, p.TelegramUserID)
		}
	}

	idTok, err := crypto.GenerateTokenBase64(6)
	if err != nil {
		return nil, nil, err
	}
	bc := &BroadcastTask{
		ID:              "bc_" + idTok,
		Message:         msg,
		TargetPeerCount: len(tgIDs),
		Status:          "pending",
		CreatedAt:       time.Now().UTC(),
	}
	s.broadcasts[bc.ID] = bc
	if err := s.saveLocked(); err != nil {
		return nil, nil, err
	}
	cp := *bc
	return &cp, tgIDs, nil
}

// ListBroadcastTasks returns recent broadcast announcements newest first.
func (s *Store) ListBroadcastTasks() []*BroadcastTask {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*BroadcastTask, 0, len(s.broadcasts))
	for _, bc := range s.broadcasts {
		cp := *bc
		out = append(out, &cp)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return out
}

// ClaimPendingBroadcast marks the oldest pending broadcast as "sent" and returns it with target Telegram IDs.
func (s *Store) ClaimPendingBroadcast() (*BroadcastTask, []int64) {
	s.mu.Lock()
	defer s.mu.Unlock()

	var oldest *BroadcastTask
	for _, bc := range s.broadcasts {
		if bc.Status == "pending" {
			if oldest == nil || bc.CreatedAt.Before(oldest.CreatedAt) {
				oldest = bc
			}
		}
	}
	if oldest == nil {
		return nil, nil
	}

	var tgIDs []int64
	seen := make(map[int64]bool)
	for _, p := range s.peers {
		if p.TelegramUserID != 0 && !seen[p.TelegramUserID] {
			seen[p.TelegramUserID] = true
			tgIDs = append(tgIDs, p.TelegramUserID)
		}
	}

	now := time.Now().UTC()
	oldest.Status = "sent"
	oldest.SentCount = len(tgIDs)
	oldest.CompletedAt = &now
	_ = s.saveLocked()

	cp := *oldest
	return &cp, tgIDs
}

// ExportBackupSnapshot returns the complete portable JSON snapshot of settings, peers, nodes, orders, promos, and broadcasts.
func (s *Store) ExportBackupSnapshot() ([]byte, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()

	payload := map[string]any{
		"backup_version": 2,
		"exported_at":    time.Now().UTC(),
		"storage_engine": s.StorageEngine(),
		"settings":       s.settings,
		"peers":          s.peers,
		"nodes":          s.nodes,
		"orders":         s.orders,
		"promos":         s.promos,
		"broadcasts":     s.broadcasts,
	}
	return json.MarshalIndent(payload, "", "  ")
}
