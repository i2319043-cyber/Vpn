package store

import (
	"path/filepath"
	"testing"
)

func tariffByID(t *testing.T, plans []TariffPlan, id string) TariffPlan {
	t.Helper()
	for _, plan := range plans {
		if plan.ID == id {
			return plan
		}
	}
	t.Fatalf("tariff %q not found", id)
	return TariffPlan{}
}

func TestDefaultBillingPricingDerivesAllTerms(t *testing.T) {
	pricing := DefaultBillingPricing()
	if err := pricing.Validate(); err != nil {
		t.Fatalf("default pricing is invalid: %v", err)
	}
	plans := pricing.TariffPlans()

	month := tariffByID(t, plans, "pro_30d")
	if month.PriceRUB != 190 || month.PriceStars != 100 || month.PriceUSDT != 2.20 {
		t.Fatalf("unexpected monthly prices: %+v", month)
	}
	quarter := tariffByID(t, plans, "pro_90d")
	if quarter.PriceRUB != 456 || quarter.PriceStars != 240 || quarter.PriceUSDT != 5.28 {
		t.Fatalf("unexpected three-month prices: %+v", quarter)
	}
	year := tariffByID(t, plans, "pro_365d")
	if year.PriceRUB != 1596 || year.PriceStars != 840 || year.PriceUSDT != 18.48 {
		t.Fatalf("unexpected annual prices: %+v", year)
	}
	if quarter.Name != "Astra Pro — 3 месяца (-20%)" || year.Name != "Astra Max — 1 год (-30%)" {
		t.Fatalf("discounts are not reflected in plan names: quarter=%q year=%q", quarter.Name, year.Name)
	}
}

func TestBillingPricingValidation(t *testing.T) {
	valid := DefaultBillingPricing()
	invalidCases := []struct {
		name   string
		mutate func(*BillingPricing)
	}{
		{"zero rubles", func(p *BillingPricing) { p.MonthlyPriceRUB = 0 }},
		{"zero stars", func(p *BillingPricing) { p.MonthlyPriceStars = 0 }},
		{"discount above maximum", func(p *BillingPricing) { p.ThreeMonthDiscountPercent = 101 }},
		{"negative discount", func(p *BillingPricing) { p.AnnualDiscountPercent = -1 }},
		{"too many USDT decimals", func(p *BillingPricing) { p.MonthlyPriceUSDT = 2.201 }},
	}
	for _, tc := range invalidCases {
		t.Run(tc.name, func(t *testing.T) {
			pricing := valid
			tc.mutate(&pricing)
			if err := pricing.Validate(); err == nil {
				t.Fatal("expected pricing validation error")
			}
		})
	}
}

func TestPriceChangeKeepsExistingPendingOrderAmount(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "state.json"), "0.0.0.0:51820", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	existing, err := st.CreatePaymentOrder(2001, "customer", "Customer", "pro_90d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	if existing.Amount != 456 {
		t.Fatalf("existing order amount = %v, want initial 456 RUB", existing.Amount)
	}

	pricing := DefaultBillingPricing()
	pricing.MonthlyPriceRUB = 200
	pricing.ThreeMonthDiscountPercent = 15
	if err := st.UpdateBillingPricing(pricing); err != nil {
		t.Fatal(err)
	}

	orders, _ := st.ListOrders()
	if len(orders) != 1 || orders[0].ID != existing.ID || orders[0].Amount != 456 || orders[0].Status != "pending" {
		t.Fatalf("existing order changed after price update: %+v", orders)
	}
	newOrder, err := st.CreatePaymentOrder(2002, "customer2", "Customer 2", "pro_90d", "yookassa")
	if err != nil {
		t.Fatal(err)
	}
	if newOrder.Amount != 510 {
		t.Fatalf("new order amount = %v, want 510 RUB", newOrder.Amount)
	}

	_, completed, err := st.CompletePaymentOrder(existing.ID)
	if err != nil {
		t.Fatal(err)
	}
	if completed.Amount != 456 || completed.Days != 90 {
		t.Fatalf("completed old order = %+v, want original 456 RUB amount and 90 days", completed)
	}
}

func TestBillingPricingPersistsAndSetsNewOrderAmount(t *testing.T) {
	for _, extension := range []string{".json", ".db"} {
		t.Run(extension, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "billing-state"+extension)
			st, err := Open(path, "0.0.0.0:51820", "test-admin")
			if err != nil {
				t.Fatal(err)
			}

			pricing := DefaultBillingPricing()
			pricing.MonthlyPriceRUB = 200
			pricing.ThreeMonthDiscountPercent = 15
			if err := st.UpdateBillingPricing(pricing); err != nil {
				_ = st.Close()
				t.Fatal(err)
			}
			order, err := st.CreatePaymentOrder(1001, "customer", "Customer", "pro_90d", "yookassa")
			if err != nil {
				_ = st.Close()
				t.Fatal(err)
			}
			if order.Amount != 510 {
				_ = st.Close()
				t.Fatalf("new order amount = %v, want 510 RUB", order.Amount)
			}
			if err := st.Close(); err != nil {
				t.Fatal(err)
			}

			reopened, err := Open(path, "0.0.0.0:51820", "test-admin")
			if err != nil {
				t.Fatal(err)
			}
			defer reopened.Close()
			if got := reopened.GetBillingPricing(); got != pricing {
				t.Fatalf("pricing after reopen = %+v, want %+v", got, pricing)
			}
			if got, ok := reopened.GetTariffPlan("pro_90d"); !ok || got.PriceRUB != 510 {
				t.Fatalf("persisted three-month plan = %+v (ok=%v), want 510 RUB", got, ok)
			}
		})
	}
}
