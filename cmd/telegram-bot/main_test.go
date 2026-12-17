package main

import (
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
