package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestMainMenuUsesConfiguredPlanPrices(t *testing.T) {
	bot := &BotService{
		tariffPlans: []botTariffPlan{
			{ID: "pro_30d", PriceRUB: 190, PriceStars: 100, PriceUSDT: 2.20},
			{ID: "pro_90d", PriceRUB: 456, PriceStars: 240, PriceUSDT: 5.28},
			{ID: "pro_365d", PriceRUB: 1596, PriceStars: 840, PriceUSDT: 18.48},
		},
	}
	var labels []string
	for _, row := range bot.mainMenuKeyboard() {
		for _, button := range row {
			labels = append(labels, button.Text)
		}
	}
	menu := strings.Join(labels, "\n")
	for _, want := range []string{
		"⭐ 1 мес (100 звёзд)",
		"⭐ 3 мес (240 звёзд)",
		"⭐ 1 год (840 звёзд)",
		"💳 1 мес — 190₽ (Карта/СБП)",
		"🔥 3 мес — 456₽",
		"💎 1 год — 1596₽",
		"🪙 1 мес — 2.2 USDT",
		"🪙 3 мес — 5.28 USDT",
		"🪙 1 год — 18.48 USDT",
	} {
		if !strings.Contains(menu, want) {
			t.Errorf("menu does not contain %q:\n%s", want, menu)
		}
	}
}

func TestRefreshBillingPlansUsesControlPlaneAPI(t *testing.T) {
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet || r.URL.Path != "/api/billing/v1/plans" {
			t.Errorf("unexpected API request: %s %s", r.Method, r.URL.Path)
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"plans":[
			{"id":"pro_30d","name":"month","days":30,"price_rub":201,"price_stars":101,"price_usdt":2.21},
			{"id":"pro_90d","name":"quarter","days":90,"price_rub":483,"price_stars":243,"price_usdt":5.61},
			{"id":"pro_365d","name":"year","days":365,"price_rub":1680,"price_stars":900,"price_usdt":20.16}
		]}`))
	}))
	defer api.Close()

	bot := &BotService{
		controlPlaneURL: api.URL,
		httpClient:      api.Client(),
	}
	bot.refreshBillingPlans()

	plans := bot.currentTariffPlans()
	if got := planByID(plans, "pro_90d"); got.PriceRUB != 483 || got.PriceStars != 243 || got.PriceUSDT != 5.61 {
		t.Fatalf("bot did not load the server's three-month price: %+v", got)
	}
	var labels []string
	for _, row := range bot.mainMenuKeyboard() {
		for _, button := range row {
			labels = append(labels, button.Text)
		}
	}
	menu := strings.Join(labels, "\n")
	for _, want := range []string{
		"💳 1 мес — 201₽ (Карта/СБП)",
		"🔥 3 мес — 483₽",
		"💎 1 год — 1680₽",
		"⭐ 1 мес (101 звезда)",
		"⭐ 3 мес (243 звезды)",
		"🪙 1 год — 20.16 USDT",
	} {
		if !strings.Contains(menu, want) {
			t.Errorf("menu does not reflect the API plan %q:\n%s", want, menu)
		}
	}
}

func TestFormatUSDTAmountAvoidsUnneededTrailingZeroes(t *testing.T) {
	cases := map[float64]string{
		2.20:  "2.2",
		5.28:  "5.28",
		18.48: "18.48",
	}
	for input, want := range cases {
		if got := formatUSDTAmount(input); got != want {
			t.Errorf("formatUSDTAmount(%v) = %q, want %q", input, got, want)
		}
	}
}

func TestFormatStarsAmountUsesRussianPluralForms(t *testing.T) {
	cases := map[int]string{
		1:   "1 звезда",
		2:   "2 звезды",
		4:   "4 звезды",
		5:   "5 звёзд",
		11:  "11 звёзд",
		21:  "21 звезда",
		24:  "24 звезды",
		101: "101 звезда",
	}
	for input, want := range cases {
		if got := formatStarsAmount(input); got != want {
			t.Errorf("formatStarsAmount(%d) = %q, want %q", input, got, want)
		}
	}
}
