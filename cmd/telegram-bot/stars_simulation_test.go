package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path/filepath"
	"strings"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/api"
	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

// This is an isolated simulation: the only real server is a local httptest server,
// Telegram requests are intercepted, and the database is temporary.
func TestStarsPaymentSimulation(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	settings := st.GetSettings()
	prefix, err := netip.ParsePrefix(settings.SubnetCIDR)
	if err != nil {
		t.Fatal(err)
	}
	dev := tun.NewVirtualTUN("stars-test", prefix.Addr().As4(), settings.MTU, true)
	vpn, err := engine.NewServer(st, "127.0.0.1:0", dev, "virtual-tun")
	if err != nil {
		t.Fatal(err)
	}
	defer vpn.Close()
	server := httptest.NewServer(api.NewServer(st, vpn, true).Handler())
	defer server.Close()

	var invoice struct {
		ChatID   int64  `json:"chat_id"`
		Currency string `json:"currency"`
		Payload  string `json:"payload"`
		Prices   []struct {
			Amount int `json:"amount"`
		} `json:"prices"`
	}
	var checkout struct {
		ID string `json:"pre_checkout_query_id"`
		OK bool   `json:"ok"`
	}
	var message string
	bot := &BotService{
		botToken:        "test-token-not-real",
		controlPlaneURL: server.URL,
		httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == server.Listener.Addr().String() {
				return http.DefaultTransport.RoundTrip(req)
			}
			if req.URL.Host != "api.telegram.org" {
				t.Fatalf("unexpected external request to %q", req.URL.Host)
			}
			switch {
			case strings.HasSuffix(req.URL.Path, "/sendInvoice"):
				if err := json.NewDecoder(req.Body).Decode(&invoice); err != nil {
					t.Fatal(err)
				}
			case strings.HasSuffix(req.URL.Path, "/answerPreCheckoutQuery"):
				if err := json.NewDecoder(req.Body).Decode(&checkout); err != nil {
					t.Fatal(err)
				}
			case strings.HasSuffix(req.URL.Path, "/sendMessage"):
				var data struct {
					Text string `json:"text"`
				}
				if err := json.NewDecoder(req.Body).Decode(&data); err != nil {
					t.Fatal(err)
				}
				message = data.Text
			}
			return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"ok":true}`)), Request: req}, nil
		})},
	}

	bot.handleUpdate(tgUpdate{CallbackQuery: &tgCallbackQuery{
		ID: "test-buy", From: tgUser{ID: 700100, FirstName: "Test"},
		Message: &tgMessage{Chat: tgChat{ID: 700100}}, Data: "buy:pro_30d:tg_stars",
	}})
	if invoice.Payload == "" || invoice.Currency != "XTR" || invoice.ChatID != 700100 || len(invoice.Prices) != 1 || invoice.Prices[0].Amount != 100 {
		t.Fatalf("incorrect simulated Stars invoice: %+v", invoice)
	}
	order, err := st.GetPaymentOrder(invoice.Payload)
	if err != nil || order.Status != "pending" || order.Provider != "tg_stars" {
		t.Fatalf("invoice did not create a pending Stars order: %+v, %v", order, err)
	}
	bot.handleUpdate(tgUpdate{PreCheckoutQuery: &tgPreCheckoutQuery{
		ID: "test-checkout", From: tgUser{ID: 700100}, Currency: "XTR", TotalAmount: 100, InvoicePayload: invoice.Payload,
	}})
	if !checkout.OK || checkout.ID != "test-checkout" {
		t.Fatalf("pre-checkout was not confirmed: %+v", checkout)
	}
	peer, err := st.GetPeer(order.PeerID)
	if err != nil || peer.Enabled || peer.ExpiresAt != nil {
		t.Fatalf("pre-checkout activated access prematurely: %+v, %v", peer, err)
	}
	payment := tgUpdate{Message: &tgMessage{
		From: tgUser{ID: 700100}, Chat: tgChat{ID: 700100},
		SuccessfulPayment: &tgSuccessfulPayment{Currency: "XTR", TotalAmount: 100, InvoicePayload: invoice.Payload, TelegramPaymentChargeID: "test-charge"},
	}}
	bot.handleUpdate(payment)
	paid, err := st.GetPaymentOrder(order.ID)
	if err != nil || paid.Status != "paid" {
		t.Fatalf("simulated payment did not complete order: %+v, %v", paid, err)
	}
	peer, err = st.GetPeer(order.PeerID)
	if err != nil || !peer.Enabled || peer.ExpiresAt == nil || !strings.Contains(message, peer.SubscriptionToken) {
		t.Fatalf("simulated payment did not activate and deliver key: peer=%+v err=%v message=%q", peer, err, message)
	}
	expires := *peer.ExpiresAt
	bot.handleUpdate(payment)
	peer, err = st.GetPeer(order.PeerID)
	if err != nil || peer.ExpiresAt == nil || !peer.ExpiresAt.Equal(expires) {
		t.Fatalf("repeated successful payment extended subscription twice: %+v, %v", peer, err)
	}
}

// Documents a current limitation discovered during the simulation, not a security guarantee:
// even an unknown order and mismatched amount are accepted at pre-checkout.
func TestStarsSimulationDocumentsUnvalidatedPreCheckout(t *testing.T) {
	var accepted bool
	bot := &BotService{botToken: "test-token-not-real", httpClient: &http.Client{Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
		if req.URL.Host != "api.telegram.org" || !strings.HasSuffix(req.URL.Path, "/answerPreCheckoutQuery") {
			t.Fatalf("unexpected request: %s", req.URL.Host)
		}
		var answer struct {
			OK bool `json:"ok"`
		}
		if err := json.NewDecoder(req.Body).Decode(&answer); err != nil {
			t.Fatal(err)
		}
		accepted = answer.OK
		return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"ok":true}`)), Request: req}, nil
	})}}
	bot.handleUpdate(tgUpdate{PreCheckoutQuery: &tgPreCheckoutQuery{
		ID: "invalid", From: tgUser{ID: 999}, Currency: "USD", TotalAmount: 1, InvoicePayload: "unknown-order",
	}})
	if !accepted {
		t.Fatal("behavior changed: update this test to require validation")
	}
	t.Log("WARNING: invalid Stars pre-checkout was accepted without validating order, buyer, currency, or amount")
}
