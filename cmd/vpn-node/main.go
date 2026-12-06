package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

type syncResponse struct {
	NodeID     string               `json:"node_id"`
	NodeName   string               `json:"node_name"`
	SubnetCIDR string               `json:"subnet_cidr"`
	MTU        int                  `json:"mtu"`
	Peers      []store.NodeSyncPeer `json:"peers"`
}

func main() {
	var (
		controlURL     = flag.String("control-url", "http://127.0.0.1:8080", "Base HTTP URL of AstraVPN Control Plane")
		agentToken     = flag.String("agent-token", "", "Node Agent Token issued in Admin Panel (agt_...)")
		udpAddr        = flag.String("udp", "0.0.0.0:51821", "UDP listen address for AstraVPN data plane")
		tlsAddr        = flag.String("tls", "0.0.0.0:8444", "TCP/TLS 1.3 fallback listen address")
		tlsCert        = flag.String("tls-cert", "", "PEM certificate for the TLS fallback (real Let's Encrypt cert preferred)")
		tlsKey         = flag.String("tls-key", "", "PEM private key for the TLS fallback")
		publicEndpoint = flag.String("public-endpoint", "", "Optional public host:port advertised to mobile clients")
		privKeyHex     = flag.String("private-key", "", "Node static X25519 private key hex (generated if empty)")
		stateFile      = flag.String("data", "./data/vpn-node-cache.json", "Local cache file for node state")
		tunName        = flag.String("tun", "astra-node0", "Kernel TUN device name")
		virtualOnly    = flag.Bool("virtual-tun", false, "Force userspace VirtualTUN instead of /dev/net/tun")
	)
	flag.Parse()

	if strings.TrimSpace(*agentToken) == "" {
		log.Fatal("--agent-token is required (create a node in Admin Panel -> Узлы кластера)")
	}

	st, err := store.Open(*stateFile, *udpAddr, "unused")
	if err != nil {
		log.Fatalf("open node local store: %v", err)
	}

	// Override node keypair if explicitly provided from Control Plane deploy command
	var nodeKP *crypto.KeyPair
	if *privKeyHex != "" {
		nodeKP, err = crypto.KeyPairFromPrivateHex(*privKeyHex)
		if err != nil {
			log.Fatalf("invalid --private-key: %v", err)
		}
	} else {
		settings := st.GetSettings()
		nodeKP, err = crypto.KeyPairFromPrivateHex(settings.PrivateKeyHex)
		if err != nil {
			log.Fatalf("load local keypair: %v", err)
		}
	}

	// Initial sync with Control Plane before opening tunnel
	httpClient := &http.Client{Timeout: 8 * time.Second}
	syncEndpoint := strings.TrimRight(*controlURL, "/") + "/api/node/v1/sync"

	doSync := func(activeCount int, deltas map[string][2]uint64) (*syncResponse, error) {
		reqBody, _ := json.Marshal(map[string]any{
			"public_key_hex":  nodeKP.PublicHex(),
			"endpoint":        *publicEndpoint,
			"active_sessions": activeCount,
			"traffic_deltas":  deltas,
		})
		req, err := http.NewRequest(http.MethodPost, syncEndpoint, bytes.NewReader(reqBody))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+strings.TrimSpace(*agentToken))

		resp, err := httpClient.Do(req)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			return nil, fmt.Errorf("control plane HTTP %d", resp.StatusCode)
		}
		var sr syncResponse
		if err := json.NewDecoder(resp.Body).Decode(&sr); err != nil {
			return nil, err
		}
		st.SyncFromPeersSnapshot(sr.Peers, sr.SubnetCIDR, sr.MTU)
		return &sr, nil
	}

	initSync, err := doSync(0, nil)
	if err != nil {
		log.Printf("Warning: initial Control Plane sync failed (%v); starting with cached state", err)
	} else {
		log.Printf("Synced with Control Plane as node %q (%s) — loaded %d peers",
			initSync.NodeName, initSync.NodeID, len(initSync.Peers))
	}

	settings := st.GetSettings()
	prefix, err := netip.ParsePrefix(settings.SubnetCIDR)
	if err != nil {
		log.Fatalf("invalid subnet %q: %v", settings.SubnetCIDR, err)
	}

	var (
		tunDev  tun.Device
		tunMode string
	)
	if !*virtualOnly {
		if kTun, err := tun.Open(*tunName, settings.SubnetCIDR, settings.MTU); err == nil {
			tunDev = kTun
			tunMode = "kernel-tun"
		}
	}
	if tunDev == nil {
		tunDev = tun.NewVirtualTUN(*tunName, prefix.Addr().As4(), settings.MTU, true)
		tunMode = "virtual-tun"
	}

	vpnEngine, err := engine.NewServerWithKeyPair(st, nodeKP, *udpAddr, tunDev, tunMode)
	if err != nil {
		log.Fatalf("start node engine: %v", err)
	}
	if *tlsAddr != "" {
		if err := vpnEngine.EnableTLSFallbackWithCert(*tlsAddr, *tlsCert, *tlsKey); err != nil {
			log.Printf("Node TLS fallback listener warning (%s): %v", *tlsAddr, err)
		}
	}
	vpnEngine.Start()
	defer vpnEngine.Close()

	// Periodic Control Plane sync & traffic reporting loop
	stopCh := make(chan struct{})
	lastReported := make(map[string][2]uint64)

	go func() {
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-stopCh:
				return
			case <-ticker.C:
				sessions := vpnEngine.ActiveSessions()
				deltas := make(map[string][2]uint64)
				for _, s := range sessions {
					prev := lastReported[s.PeerID]
					var dRx, dTx uint64
					if s.SessionBytesRx > prev[0] {
						dRx = s.SessionBytesRx - prev[0]
					}
					if s.SessionBytesTx > prev[1] {
						dTx = s.SessionBytesTx - prev[1]
					}
					if dRx > 0 || dTx > 0 {
						deltas[s.PeerID] = [2]uint64{dRx, dTx}
						lastReported[s.PeerID] = [2]uint64{s.SessionBytesRx, s.SessionBytesTx}
					}
				}
				if _, err := doSync(len(sessions), deltas); err != nil {
					log.Printf("Control Plane sync warning: %v", err)
				}
			}
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh
	close(stopCh)
	log.Println("Shutting down AstraVPN Node Agent...")
}
