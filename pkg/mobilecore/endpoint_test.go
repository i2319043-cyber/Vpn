package mobilecore

import (
	"github.com/i2319043-cyber/Vpn/internal/store"
	"testing"
)

func TestRepairLoopbackTLS(t *testing.T) {
	tests := []struct{ udp, tls, want string }{
		{"vpn.example.com:51820", "127.0.0.1:8443", "vpn.example.com:8443"},
		{"203.0.113.5:51820", "localhost:8443", "203.0.113.5:8443"},
		{"127.0.0.1:51820", "127.0.0.1:8443", "127.0.0.1:8443"},
		{"vpn.example.com:51820", "other.example.com:8443", "other.example.com:8443"},
		{"vpn.example.com:51820", "wss://vpn.example.com/ws", "wss://vpn.example.com/ws"},
		{"invalid", "127.0.0.1:8443", "127.0.0.1:8443"},
	}
	for _, tt := range tests {
		cfg := &store.ClientProfileConfig{ServerEndpoint: tt.udp, TLSEndpoint: tt.tls}
		repairLoopbackTLS(cfg)
		if cfg.TLSEndpoint != tt.want {
			t.Errorf("%s %s: got %s want %s", tt.udp, tt.tls, cfg.TLSEndpoint, tt.want)
		}
	}
}
