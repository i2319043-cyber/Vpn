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

// GetBankTransferSettings returns the operator-configured manual transfer method.
func (s *Store) GetBankTransferSettings() BankTransferSettings {
	s.mu.RLock()
	settings := s.settings.BankTransfer.Clone()
	s.mu.RUnlock()
	return settings
}

// UpdateBankTransferSettings saves bank details and pricing only after validating the full config
// when the method is enabled. All fields are operator-supplied; no country, currency, or account
// details are inferred by the server.
func (s *Store) UpdateBankTransferSettings(settings BankTransferSettings) error {
	settings.Country = strings.TrimSpace(settings.Country)
	settings.Currency = strings.ToUpper(strings.TrimSpace(settings.Currency))
	settings.BankName = strings.TrimSpace(settings.BankName)
	settings.Recipient = strings.TrimSpace(settings.Recipient)
	settings.AccountDetails = strings.TrimSpace(settings.AccountDetails)
	settings.Instructions = strings.TrimSpace(settings.Instructions)
	settings = settings.Clone()
	if err := settings.Validate(); err != nil {
		return err
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	previous := s.settings.BankTransfer
	s.settings.BankTransfer = settings
	if err := s.saveLocked(); err != nil {
		s.settings.BankTransfer = previous
		return err
	}
	return nil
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
	p.Enabled = !p.ManuallyBlocked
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
	return &cpPeer, clonePaymentOrder(order), nil
}

// CreatePaymentOrder creates a pending order for an automatic gateway or a configured bank transfer.
func (s *Store) CreatePaymentOrder(telegramID int64, username string, displayName string, planID string, provider string) (*PaymentOrder, error) {
	provider = strings.ToLower(strings.TrimSpace(provider))
	s.mu.RLock()
	plan, ok := s.findTariffPlanLocked(planID)
	bankTransfer := s.settings.BankTransfer.Clone()
	existing, exists := s.byTelegramID[telegramID]
	s.mu.RUnlock()
	if !ok || plan.IsTrial {
		return nil, errors.New("некорректный платный тариф")
	}

	amount := float64(plan.PriceRUB)
	currency := "RUB"
	var bankDetails *BankTransferPaymentDetails
	switch provider {
	case "cryptobot":
		amount = plan.PriceUSDT
		currency = "USDT"
	case "tg_stars":
		amount = float64(plan.PriceStars)
		currency = "XTR"
	case "bank_transfer":
		if !bankTransfer.Enabled || bankTransfer.Validate() != nil {
			return nil, ErrBankTransferUnavailable
		}
		var found bool
		amount, found = bankTransfer.Prices[plan.ID]
		if !found || amount <= 0 {
			return nil, ErrBankTransferUnavailable
		}
		currency = bankTransfer.Currency
		bankDetails = &BankTransferPaymentDetails{
			Country:        bankTransfer.Country,
			Currency:       bankTransfer.Currency,
			BankName:       bankTransfer.BankName,
			Recipient:      bankTransfer.Recipient,
			AccountDetails: bankTransfer.AccountDetails,
			Instructions:   bankTransfer.Instructions,
			QRPayload:      bankTransfer.QRPayload,
		}
	case "yookassa":
	default:
		return nil, fmt.Errorf("unsupported payment provider %q", provider)
	}

	// Ensure peer record exists for this Telegram user (inactive until paid if brand-new)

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
			p.Enabled = false // Activated only after a payment gateway or an administrator confirms payment
			s.rebuildIndexesLocked()
			_ = s.saveLocked()
			cp := *p
			existing = &cp
		}
		s.mu.Unlock()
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
		BankTransfer:      bankDetails,
	}
	s.orders[order.ID] = order
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return clonePaymentOrder(order), nil
}

func clonePaymentOrder(order *PaymentOrder) *PaymentOrder {
	if order == nil {
		return nil
	}
	cp := *order
	if order.TransferReportedAt != nil {
		t := *order.TransferReportedAt
		cp.TransferReportedAt = &t
	}
	if order.AccessGrantedAt != nil {
		t := *order.AccessGrantedAt
		cp.AccessGrantedAt = &t
	}
	if order.PaidAt != nil {
		t := *order.PaidAt
		cp.PaidAt = &t
	}
	if order.BankTransfer != nil {
		details := *order.BankTransfer
		cp.BankTransfer = &details
	}
	return &cp
}

// GetPaymentOrder returns a copy of an order by ID.
func (s *Store) GetPaymentOrder(orderID string) (*PaymentOrder, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	ord, ok := s.orders[orderID]
	if !ok {
		return nil, ErrOrderNotFound
	}
	return clonePaymentOrder(ord), nil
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
		return clonePaymentOrder(ord), nil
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
	return clonePaymentOrder(ord), nil
}

// ReportBankTransferPayment grants access on the customer’s claim, without marking payment as received.
// Repeated taps are idempotent; only one unverified bank transfer per user may grant access.
func (s *Store) ReportBankTransferPayment(orderID string, telegramID int64) (*PaymentOrder, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	ord, ok := s.orders[orderID]
	if !ok {
		return nil, ErrOrderNotFound
	}
	if ord.Provider != "bank_transfer" {
		return nil, ErrOrderProviderMismatch
	}
	if telegramID == 0 || ord.TelegramUserID != telegramID {
		return nil, ErrOrderNotOwned
	}
	p, ok := s.peers[ord.PeerID]
	if !ok {
		return nil, ErrPeerNotFound
	}
	if ord.Status == "awaiting_review" && ord.AccessGrantedAt != nil {
		if !p.Enabled || p.ManuallyBlocked {
			return nil, errors.New("Аккаунт заблокирован. Обратитесь в поддержку.")
		}
		return clonePaymentOrder(ord), nil
	}
	if ord.Status != "pending" && ord.Status != "awaiting_review" {
		return nil, ErrOrderNotPending
	}
	// Do not allow new claims to bypass an unresolved review or a manually disabled account.
	for _, other := range s.orders {
		if other.ID != ord.ID && other.TelegramUserID == telegramID && other.Provider == "bank_transfer" && other.Status == "awaiting_review" {
			return nil, errors.New("Предыдущий банковский перевод ещё проверяется. Обратитесь в поддержку.")
		}
	}
	if p.ManuallyBlocked || (!p.Enabled && p.ExpiresAt != nil) {
		return nil, errors.New("Аккаунт заблокирован. Обратитесь в поддержку.")
	}
	plan, found := s.findTariffPlanLocked(ord.PlanID)
	if !found {
		return nil, errors.New("plan definition missing")
	}
	previousPeer, previousOrder := *p, *ord
	now := time.Now().UTC()
	grantPaymentPlan(p, plan, ord.Days, now)
	ord.Status = "awaiting_review"
	ord.TransferReportedAt = &now
	ord.AccessGrantedAt = &now
	ord.SubscriptionToken = p.SubscriptionToken
	if err := s.saveLocked(); err != nil {
		*p, *ord = previousPeer, previousOrder
		s.dirty = true
		return nil, err
	}
	return clonePaymentOrder(ord), nil
}

// ApproveBankTransferPayment records a verified bank payment without granting the same access twice.
func (s *Store) ApproveBankTransferPayment(orderID string) (*Peer, *PaymentOrder, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	ord, ok := s.orders[orderID]
	if !ok {
		return nil, nil, ErrOrderNotFound
	}
	if ord.Provider != "bank_transfer" {
		return nil, nil, ErrOrderProviderMismatch
	}
	if ord.Status == "paid" {
		p, ok := s.peers[ord.PeerID]
		if !ok {
			return nil, nil, ErrPeerNotFound
		}
		cp := *p
		return &cp, clonePaymentOrder(ord), nil
	}
	if ord.Status != "awaiting_review" {
		return nil, nil, ErrOrderNotPending
	}
	// Older orders may have entered review before access-on-report was introduced.
	if ord.AccessGrantedAt == nil {
		return s.completePaymentOrderLocked(orderID, "awaiting_review")
	}
	p, ok := s.peers[ord.PeerID]
	if !ok {
		return nil, nil, ErrPeerNotFound
	}
	previous := *ord
	now := time.Now().UTC()
	ord.Status, ord.PaidAt = "paid", &now
	if err := s.saveLocked(); err != nil {
		*ord = previous
		s.dirty = true
		return nil, nil, err
	}
	cp := *p
	return &cp, clonePaymentOrder(ord), nil
}

// CompletePaymentOrder marks an automatically confirmed invoice as paid and extends/activates the
// user's VPN subscription. Idempotent: a repeated webhook cannot double-credit subscription days.
func (s *Store) CompletePaymentOrder(orderID string) (*Peer, *PaymentOrder, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ord, ok := s.orders[orderID]; ok && ord.Provider == "bank_transfer" {
		return nil, nil, ErrOrderProviderMismatch
	}
	return s.completePaymentOrderLocked(orderID, "pending")
}

func (s *Store) completePaymentOrderLocked(orderID string, requiredStatus string) (*Peer, *PaymentOrder, error) {
	ord, ok := s.orders[orderID]
	if !ok {
		return nil, nil, ErrOrderNotFound
	}
	p, ok := s.peers[ord.PeerID]
	if !ok {
		return nil, nil, ErrPeerNotFound
	}
	if ord.Status == "paid" {
		cpP := *p
		return &cpP, clonePaymentOrder(ord), nil
	}
	if ord.Status != requiredStatus {
		return nil, nil, ErrOrderNotPending
	}

	plan, found := s.findTariffPlanLocked(ord.PlanID)
	if !found {
		return nil, nil, errors.New("plan definition missing")
	}

	previousPeer := *p
	previousOrder := *ord
	now := time.Now().UTC()
	grantPaymentPlan(p, plan, ord.Days, now)

	ord.Status = "paid"
	ord.PaidAt = &now
	ord.SubscriptionToken = p.SubscriptionToken

	if err := s.saveLocked(); err != nil {
		*p = previousPeer
		*ord = previousOrder
		s.dirty = true
		return nil, nil, err
	}
	cpP := *p
	return &cpP, clonePaymentOrder(ord), nil
}

// grantPaymentPlan applies a single order's subscription entitlement.
func grantPaymentPlan(p *Peer, plan TariffPlan, days int, now time.Time) {
	baseTime := now
	if p.ExpiresAt != nil && p.ExpiresAt.After(now) {
		baseTime = *p.ExpiresAt
	}
	newExp := baseTime.Add(time.Duration(days) * 24 * time.Hour)
	p.ExpiresAt = &newExp
	p.TrafficLimitGB = plan.TrafficLimitGB
	p.Enabled = !p.ManuallyBlocked
	p.PlanID, p.PlanName, p.PlanIsTrial = plan.ID, plan.Name, plan.IsTrial
	if !plan.IsTrial {
		p.TrafficPeriodStart = &now
		p.BytesRx, p.BytesTx = 0, 0
	}
}

// ListOrders returns recent payment orders sorted newest first, plus total revenue summary.
func (s *Store) ListOrders() ([]*PaymentOrder, float64) {
	s.mu.RLock()
	defer s.mu.RUnlock()

	out := make([]*PaymentOrder, 0, len(s.orders))
	var revenueRUBEquiv float64
	for _, o := range s.orders {
		out = append(out, clonePaymentOrder(o))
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
		p.Enabled = !p.ManuallyBlocked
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
