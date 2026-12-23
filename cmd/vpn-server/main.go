package main

import (
	"context"
	"flag"
	"log"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/api"
	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func main() {
	initialAdminPass := strings.TrimSpace(os.Getenv("ASTRAVPN_ADMIN_PASSWORD"))
	if initialAdminPass == "" {
		// Compatibility with installer-generated root-only .env files created before the
		// dedicated variable was introduced; never fall back to a static password.
		initialAdminPass = os.Getenv("ADMIN_PASSWORD")
	}
	var (
		httpAddr    = flag.String("http", "0.0.0.0:8080", "HTTP address for Admin Panel & API")
		udpAddr     = flag.String("udp", "0.0.0.0:51820", "UDP listen address for AstraVPN tunnel protocol")
		tlsAddr     = flag.String("tls", "0.0.0.0:8443", "TCP/TLS 1.3 fallback listen address")
		tlsCert     = flag.String("tls-cert", "", "PEM certificate for the TLS fallback (default: self-signed decoy)")
		tlsKey      = flag.String("tls-key", "", "PEM private key for the TLS fallback")
		dataFile    = flag.String("data", "./data/astravpn.db", "Path to persistent SQLite WAL (.db) or JSON store")
		tunName     = flag.String("tun", "astra0", "Kernel TUN device name")
		virtualOnly = flag.Bool("virtual-tun", false, "Force userspace VirtualTUN instead of kernel /dev/net/tun")
		adminPass   = flag.String("admin-pass", initialAdminPass, "Initial admin password if creating fresh store (or set ASTRAVPN_ADMIN_PASSWORD)")
		noAuth      = flag.Bool("no-auth", false, "Disable password prompt on the web panel (useful for local demo/preview)")
	)
	flag.Parse()
	if strings.TrimSpace(*adminPass) == "" {
		log.Fatal("Set a strong initial admin password with --admin-pass or ASTRAVPN_ADMIN_PASSWORD; refusing the insecure default password")
	}

	st, err := store.Open(*dataFile, *udpAddr, *adminPass)
	if err != nil {
		log.Fatalf("Failed to open state store: %v", err)
	}
	defer st.Close()

	// Monthly traffic windows: a metered peer's counters must reset even while it is idle,
	// otherwise "осталось ГБ" would stay at zero until the next handshake.
	go func() {
		ticker := time.NewTicker(30 * time.Minute)
		defer ticker.Stop()
		for range ticker.C {
			if n := st.RollTrafficPeriods(); n > 0 {
				log.Printf("Monthly traffic quotas reset for %d subscription(s)", n)
			}
		}
	}()

	// Seed a starter demo peer if store has zero peers so user can inspect/export right away
	if len(st.ListPeers()) == 0 {
		_, _ = st.CreatePeer(store.CreatePeerRequest{
			Name:           "Demo-Device-1",
			Note:           "Стартовый профиль AstraVPN",
			TrafficLimitGB: 50,
			ExpiresInDays:  30,
		})
	}

	settings := st.GetSettings()
	prefix, err := netip.ParsePrefix(settings.SubnetCIDR)
	if err != nil {
		log.Fatalf("Invalid subnet CIDR %q: %v", settings.SubnetCIDR, err)
	}

	var (
		tunDev  tun.Device
		tunMode string
	)
	if !*virtualOnly {
		kTun, err := tun.Open(*tunName, settings.SubnetCIDR, settings.MTU)
		if err == nil {
			tunDev = kTun
			tunMode = "kernel-tun"
			log.Printf("Opened Linux kernel TUN interface %q (%s, MTU %d)", kTun.Name(), settings.SubnetCIDR, settings.MTU)
		} else {
			log.Printf("Kernel TUN unavailable (%v) — falling back to userspace VirtualTUN responder", err)
		}
	}
	if tunDev == nil {
		tunDev = tun.NewVirtualTUN(*tunName, prefix.Addr().As4(), settings.MTU, true)
		tunMode = "virtual-tun"
	}

	vpnEngine, err := engine.NewServer(st, *udpAddr, tunDev, tunMode)
	if err != nil {
		log.Fatalf("Failed to start AstraVPN UDP engine: %v", err)
	}
	if *tlsAddr != "" {
		// A real certificate makes the fallback look like ordinary HTTPS to DPI; without one the
		// engine falls back to the built-in self-signed decoy (lab/demo only).
		if err := vpnEngine.EnableTLSFallbackWithCert(*tlsAddr, *tlsCert, *tlsKey); err != nil {
			log.Printf("TLS fallback listener warning (%s): %v", *tlsAddr, err)
		}
	}
	vpnEngine.Start()
	defer vpnEngine.Close()

	apiSrv := api.NewServer(st, vpnEngine, *noAuth)
	httpServer := &http.Server{
		Addr:              *httpAddr,
		Handler:           apiSrv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	go func() {
		log.Printf("AstraVPN Management Panel listening on http://%s", *httpAddr)
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("HTTP server error: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)
	for {
		sig := <-sigCh
		if sig == syscall.SIGHUP {
			// Certificate renewal without a restart: existing tunnels stay up, new handshakes get
			// the fresh certificate. Restarting the service instead would drop every connection —
			// including the SSH session of an operator who is working through the VPN itself.
			if err := vpnEngine.ReloadTLSCertificate(); err != nil {
				log.Printf("TLS certificate reload failed (service keeps running): %v", err)
			}
			continue
		}
		log.Printf("Received %v — shutting down AstraVPN...", sig)
		break
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(ctx)
}
