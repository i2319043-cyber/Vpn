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
	if plans["pro_90d"].PriceRUB != 456 || plans["pro_365d"].PriceRUB != 1596 {
		t.Fatalf("public plans did not use configured RUB pricing: 3m=%d year=%d", plans["pro_90d"].PriceRUB, plans["pro_365d"].PriceRUB)
	}
	if plans["pro_365d"].PriceStars != 840 || math.Abs(plans["pro_365d"].PriceUSDT-18.48) > 1e-9 {
		t.Fatalf("public plans did not use configured non-RUB pricing: %+v", plans["pro_365d"])
	}
}
