package api

import (
	"encoding/json"
	"math"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
)

func TestBillingPricingUpdateDrivesPublicPlans(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer st.Close()

	h := NewServer(st, (*engine.Server)(nil), true).Handler()
	payload := `{"monthly_price_rub":190,"monthly_price_stars":100,"monthly_price_usdt":2.2,"three_month_discount_percent":20,"annual_discount_percent":30}`
	put := httptest.NewRecorder()
	h.ServeHTTP(put, httptest.NewRequest(http.MethodPut, "/api/billing/pricing", strings.NewReader(payload)))
	if put.Code != http.StatusOK {
		t.Fatalf("update pricing returned %d: %s", put.Code, put.Body.String())
	}

	get := httptest.NewRecorder()
	h.ServeHTTP(get, httptest.NewRequest(http.MethodGet, "/api/billing/v1/plans", nil))
	if get.Code != http.StatusOK {
		t.Fatalf("get plans returned %d: %s", get.Code, get.Body.String())
	}
	var result struct {
		Plans []store.TariffPlan `json:"plans"`
	}
	if err := json.Unmarshal(get.Body.Bytes(), &result); err != nil {
		t.Fatalf("decode plans: %v", err)
	}
	plans := make(map[string]store.TariffPlan, len(result.Plans))
	for _, plan := range result.Plans {
		plans[plan.ID] = plan
	}
	month := plans["pro_30d"]
	if month.PriceRUB != 190 || month.PriceStars != 100 || math.Abs(month.PriceUSDT-2.20) > 1e-9 {
		t.Fatalf("public API returned unexpected monthly prices: %+v", month)
	}
	quarter := plans["pro_90d"]
	if quarter.PriceRUB != 456 || quarter.PriceStars != 240 || math.Abs(quarter.PriceUSDT-5.28) > 1e-9 || !strings.Contains(quarter.Name, "-20%") {
		t.Fatalf("public API returned unexpected three-month plan: %+v", quarter)
	}
	year := plans["pro_365d"]
	if year.PriceRUB != 1596 || year.PriceStars != 840 || math.Abs(year.PriceUSDT-18.48) > 1e-9 || !strings.Contains(year.Name, "-30%") {
		t.Fatalf("public API returned unexpected annual plan: %+v", year)
	}
}
