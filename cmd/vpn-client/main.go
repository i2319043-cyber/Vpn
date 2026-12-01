package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

func main() {
	var (
		configPath  = flag.String("config", "", "Path to exported .astravpn.json profile")
		astraURI    = flag.String("uri", "", "astra:// connection URI exported from panel")
		endpointOvr = flag.String("endpoint", "", "Optional server UDP host:port override")
		tunName     = flag.String("tun", "astra-cli0", "Local TUN interface name")
		virtualOnly = flag.Bool("virtual-tun", false, "Run in userspace VirtualTUN mode without modifying OS interfaces")
		pingGateway = flag.Bool("ping-test", false, "Send 4 encrypted IPv4 ICMP pings through tunnel and exit")
	)
	flag.Parse()

	var (
		cfg *store.ClientProfileConfig
		err error
	)

	switch {
	case *astraURI != "":
		cfg, err = store.ParseAstraURI(*astraURI)
		if err != nil {
			log.Fatalf("Invalid --uri: %v", err)
		}
	case *configPath != "":
		raw, err := os.ReadFile(*configPath)
		if err != nil {
			log.Fatalf("Read config %q: %v", *configPath, err)
		}
		var parsed store.ClientProfileConfig
		if err := json.Unmarshal(raw, &parsed); err != nil {
			log.Fatalf("Parse JSON config: %v", err)
		}
		cfg = &parsed
	default:
		fmt.Fprintln(os.Stderr, "Usage: vpn-client --uri 'astra://...' OR --config profile.astravpn.json [--endpoint host:port] [--ping-test]")
		os.Exit(2)
	}

	addr4, err := netip.ParseAddr(cfg.AssignedIP)
	if err != nil || !addr4.Is4() {
		log.Fatalf("Invalid assigned_ip %q in profile", cfg.AssignedIP)
	}
	vip := addr4.As4()

	var (
		tunDev tun.Device
		vTun   *tun.VirtualTUN
	)

	if *virtualOnly || *pingGateway {
		vTun = tun.NewVirtualTUN(*tunName, vip, cfg.MTU, false)
		tunDev = vTun
	} else {
		cidr := fmt.Sprintf("%s/%d", cfg.AssignedIP, cfg.SubnetPrefix)
		kTun, err := tun.Open(*tunName, cidr, cfg.MTU)
		if err != nil {
			log.Printf("Kernel TUN open failed (%v), falling back to VirtualTUN", err)
			vTun = tun.NewVirtualTUN(*tunName, vip, cfg.MTU, false)
			tunDev = vTun
		} else {
			tunDev = kTun
			log.Printf("Configured kernel TUN %s with %s (MTU %d)", kTun.Name(), cidr, cfg.MTU)
		}
	}

	cli, err := engine.NewClient(cfg, *endpointOvr, tunDev)
	if err != nil {
		log.Fatalf("Init client failed: %v", err)
	}
	defer cli.Close()

	log.Printf("Connecting profile %q to AstraVPN server...", cfg.ProfileName)
	t0 := time.Now()
	if err := cli.Handshake(5 * time.Second); err != nil {
		log.Fatalf("Handshake failed: %v", err)
	}
	log.Printf("Tunnel established in %.2f ms! Assigned VIP: %s (morphing=%v)",
		float64(time.Since(t0).Microseconds())/1000.0, cli.AssignedCIDR(), cfg.Morphing)

	if err := cli.StartForwarding(); err != nil {
		log.Fatalf("Start forwarding: %v", err)
	}

	if *pingGateway && vTun != nil {
		gwIP := vip
		gwIP[3] = 1 // 10.8.0.1 gateway convention
		rxCh := make(chan []byte, 8)
		vTun.SetPacketSink(func(pkt []byte) {
			select {
			case rxCh <- pkt:
			default:
			}
		})

		fmt.Printf("PING %s via encrypted AstraVPN tunnel:\n", net.IP(gwIP[:]).String())
		okCount := 0
		for seq := uint16(1); seq <= 4; seq++ {
			req := tun.BuildICMPEchoRequest(vip, gwIP, seq, []byte("AstraVPN-CLI-Ping"))
			sentAt := time.Now()
			vTun.InjectPacket(req)
			select {
			case rep := <-rxCh:
				rtt := float64(time.Since(sentAt).Microseconds()) / 1000.0
				fmt.Printf("  %d bytes from %s: icmp_seq=%d time=%.2f ms (AES-256-GCM)\n",
					len(rep), net.IP(gwIP[:]).String(), seq, rtt)
				okCount++
			case <-time.After(1 * time.Second):
				fmt.Printf("  icmp_seq=%d timeout\n", seq)
			}
			time.Sleep(150 * time.Millisecond)
		}
		if okCount == 0 {
			os.Exit(1)
		}
		return
	}

	log.Println("AstraVPN tunnel is active. Press Ctrl+C to disconnect.")
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh
	log.Println("Disconnecting...")
}
