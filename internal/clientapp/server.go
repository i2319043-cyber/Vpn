package clientapp

import (
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

//go:embed static/*
var staticFS embed.FS

// AppDaemon backs the Graphical Client App (Android simulator & Desktop GUI shell),
// driving a real AstraVPN UDP + VirtualTUN tunnel and communicating with the Control Plane API.
type AppDaemon struct {
	defaultControlPlaneURL string

	mu              sync.Mutex
	activeClient    *engine.Client
	vTun            *tun.VirtualTUN
	connectedNode   string
	connectedRegion string
	connectedCC     string
	assignedIP      string
	connectedAt     time.Time
	lastRTTMs       float64
	pingCh          chan []byte
}

// NewAppDaemon creates a client application backend instance.
func NewAppDaemon(defaultControlPlaneURL string) *AppDaemon {
	return &AppDaemon{
		defaultControlPlaneURL: strings.TrimRight(defaultControlPlaneURL, "/"),
	}
}

// Handler returns the HTTP handler serving the Android-styled Client App UI and local daemon control endpoints.
func (a *AppDaemon) Handler() http.Handler {
	mux := http.NewServeMux()

	mux.HandleFunc("GET /api/app/bootstrap", a.handleBootstrap)
	mux.HandleFunc("POST /api/app/subscription", a.handleFetchSubscription)
	mux.HandleFunc("POST /api/app/connect", a.handleConnect)
	mux.HandleFunc("POST /api/app/disconnect", a.handleDisconnect)
	mux.HandleFunc("GET /api/app/status", a.handleStatus)
	mux.HandleFunc("POST /api/app/ping", a.handlePing)

	sub, _ := fs.Sub(staticFS, "static")
	mux.Handle("/", http.FileServer(http.FS(sub)))

	return withCORS(mux)
}

func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := strings.TrimSpace(r.Header.Get("Origin"))
		if origin != "" {
			if !isLocalClientOrigin(origin, r.Host) {
				http.Error(w, "origin not allowed", http.StatusForbidden)
				return
			}
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Add("Vary", "Origin")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
		}
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

// isLocalClientOrigin restricts browser access to a loopback-origin page served by this
// daemon. Echoing arbitrary Origin values here would let every website drive the unauthenticated
// connect/disconnect API and read local state; checking Host as well also blocks DNS-rebinding.
func isLocalClientOrigin(rawOrigin, requestHost string) bool {
	origin, err := url.Parse(rawOrigin)
	if err != nil || origin.Scheme != "http" || origin.Host == "" || origin.User != nil ||
		origin.Path != "" || origin.RawQuery != "" || origin.Fragment != "" {
		return false
	}
	originHost, originPort, ok := loopbackHostPort(origin.Host)
	if !ok {
		return false
	}
	requestHostName, requestPort, ok := loopbackHostPort(requestHost)
	return ok && originHost == requestHostName && originPort == requestPort
}

func loopbackHostPort(authority string) (string, string, bool) {
	host, port, err := net.SplitHostPort(authority)
	if err != nil {
		// A bare hostname/IP has no explicit port; HTTP's default is 80.
		if strings.Contains(err.Error(), "missing port in address") {
			host, port = authority, "80"
		} else {
			return "", "", false
		}
	}
	if _, err := strconv.Atoi(port); err != nil {
		return "", "", false
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return "localhost", port, true
	}
	ip, err := netip.ParseAddr(host)
	if err != nil || !ip.IsLoopback() {
		return "", "", false
	}
	return ip.String(), port, true
}

// handleBootstrap fetches a ready-to-test demo subscription token from the local Control Plane if available,
// so the user can test 1-tap login immediately in the preview.
func (a *AppDaemon) handleBootstrap(w http.ResponseWriter, r *http.Request) {
	demoToken := ""
	client := &http.Client{Timeout: 2 * time.Second}
	if resp, err := client.Get(a.defaultControlPlaneURL + "/api/peers"); err == nil {
		defer resp.Body.Close()
		var data struct {
			Peers []struct {
				SubscriptionToken string `json:"subscription_token"`
				Allowed           bool   `json:"allowed"`
			} `json:"peers"`
		}
		if json.NewDecoder(resp.Body).Decode(&data) == nil {
			for _, p := range data.Peers {
				if p.Allowed && p.SubscriptionToken != "" {
					demoToken = p.SubscriptionToken
					break
				}
			}
		}
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"default_control_plane": a.defaultControlPlaneURL,
		"demo_sub_token":        demoToken,
	})
}

func (a *AppDaemon) handleFetchSubscription(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ControlPlaneURL string `json:"control_plane_url"`
		Token           string `json:"token"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid request"})
		return
	}

	tok := strings.TrimSpace(body.Token)
	if tok == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "Введите код подписки sub_... или ссылку astra://"})
		return
	}

	// Support direct astra:// URI import as single-node manifest
	if strings.HasPrefix(tok, "astra://") {
		cfg, err := store.ParseAstraURI(tok)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
			return
		}
		manifest := store.ClientSubscriptionManifest{
			SubscriptionToken: "direct_uri",
			UserName:          cfg.ProfileName,
			Allowed:           true,
			AssignedIP:        cfg.AssignedIP,
			RecommendedNodeID: "direct_node",
			Nodes: []store.ClientNodeOption{
				{
					ID:           "direct_node",
					Name:         nonEmpty(cfg.NodeName, "Direct VPN Node"),
					Region:       cfg.ServerEndpoint,
					CountryCode:  nonEmpty(cfg.CountryCode, "SE"),
					Status:       "online",
					LoadPercent:  12,
					LatencyMs:    18,
					AstraURI:     tok,
					TunnelConfig: *cfg,
				},
			},
		}
		writeJSON(w, http.StatusOK, manifest)
		return
	}

	cpURL := strings.TrimRight(strings.TrimSpace(body.ControlPlaneURL), "/")
	if cpURL == "" {
		cpURL = a.defaultControlPlaneURL
	}

	httpClient := &http.Client{Timeout: 6 * time.Second}
	resp, err := httpClient.Get(fmt.Sprintf("%s/api/client/v1/subscription/%s", cpURL, tok))
	if err != nil {
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": fmt.Sprintf("Не удалось связаться с Control Plane: %v", err)})
		return
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(resp.StatusCode)
	_, _ = w.Write(raw)
}

func (a *AppDaemon) handleConnect(w http.ResponseWriter, r *http.Request) {
	var body struct {
		AstraURI      string   `json:"astra_uri"`
		NodeName      string   `json:"node_name"`
		Region        string   `json:"region"`
		CountryCode   string   `json:"country_code"`
		TransportMode string   `json:"transport_mode"` // "auto", "udp", "tls"
		KillSwitch    bool     `json:"kill_switch"`
		SplitApps     []string `json:"split_apps"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid request"})
		return
	}

	cfg, err := store.ParseAstraURI(body.AstraURI)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}

	addr4, err := netip.ParseAddr(cfg.AssignedIP)
	if err != nil || !addr4.Is4() {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid assigned IP"})
		return
	}
	vip := addr4.As4()

	a.mu.Lock()
	if a.activeClient != nil {
		_ = a.activeClient.Close()
		a.activeClient = nil
	}
	a.mu.Unlock()

	pingCh := make(chan []byte, 16)
	vTun := tun.NewVirtualTUN("astra-mobile0", vip, cfg.MTU, false)
	vTun.SetPacketSink(func(pkt []byte) {
		select {
		case pingCh <- pkt:
		default:
		}
	})

	cli, err := engine.NewClient(cfg, "", vTun)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	cli.SetTransportMode(body.TransportMode)

	t0 := time.Now()
	if err := cli.Handshake(4 * time.Second); err != nil {
		_ = cli.Close()
		writeJSON(w, http.StatusBadGateway, map[string]any{"error": err.Error()})
		return
	}
	hsMs := float64(time.Since(t0).Microseconds()) / 1000.0

	if err := cli.StartForwarding(); err != nil {
		_ = cli.Close()
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": err.Error()})
		return
	}

	// Send initial encrypted ICMP echo to warm up session traffic counters
	gwIP := vip
	gwIP[3] = 1
	icmp := tun.BuildICMPEchoRequest(vip, gwIP, 1, []byte("AstraVPN-Mobile-Connect"))
	tPing := time.Now()
	vTun.InjectPacket(icmp)
	rttMs := hsMs
	select {
	case <-pingCh:
		rttMs = float64(time.Since(tPing).Microseconds()) / 1000.0
	case <-time.After(400 * time.Millisecond):
	}

	a.mu.Lock()
	a.activeClient = cli
	a.vTun = vTun
	a.pingCh = pingCh
	a.connectedNode = nonEmpty(body.NodeName, cfg.NodeName)
	a.connectedRegion = body.Region
	a.connectedCC = nonEmpty(body.CountryCode, cfg.CountryCode)
	a.assignedIP = cfg.AssignedIP
	a.connectedAt = time.Now()
	a.lastRTTMs = rttMs
	a.mu.Unlock()

	writeJSON(w, http.StatusOK, map[string]any{
		"connected":    true,
		"transport":    cli.ActiveTransport(),
		"assigned_ip":  cfg.AssignedIP,
		"handshake_ms": hsMs,
		"rtt_ms":       rttMs,
	})
}

func (a *AppDaemon) handleDisconnect(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	cli := a.activeClient
	a.activeClient = nil
	a.vTun = nil
	a.mu.Unlock()

	if cli != nil {
		_ = cli.Close()
	}
	writeJSON(w, http.StatusOK, map[string]any{"connected": false})
}

func (a *AppDaemon) handleStatus(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	cli := a.activeClient
	node := a.connectedNode
	region := a.connectedRegion
	cc := a.connectedCC
	vip := a.assignedIP
	connAt := a.connectedAt
	rtt := a.lastRTTMs
	a.mu.Unlock()

	if cli == nil {
		writeJSON(w, http.StatusOK, map[string]any{
			"connected": false,
		})
		return
	}

	rx, tx := cli.Stats()
	writeJSON(w, http.StatusOK, map[string]any{
		"connected":      true,
		"transport":      cli.ActiveTransport(),
		"node_name":      node,
		"region":         region,
		"country_code":   cc,
		"assigned_ip":    vip,
		"uptime_seconds": int64(time.Since(connAt).Seconds()),
		"rx_bytes":       rx,
		"tx_bytes":       tx,
		"rtt_ms":         rtt,
	})
}

// handlePing sends a real encrypted IPv4 ICMP packet burst over the active tunnel so the user
// can see live encrypted traffic flowing in both Client App and Admin Panel.
func (a *AppDaemon) handlePing(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	cli := a.activeClient
	vTun := a.vTun
	pingCh := a.pingCh
	vipStr := a.assignedIP
	a.mu.Unlock()

	if cli == nil || vTun == nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": errors.New("tunnel is not connected").Error()})
		return
	}

	addr4, _ := netip.ParseAddr(vipStr)
	vip := addr4.As4()
	gw := vip
	gw[3] = 1

	// Drain any stale replies
	for len(pingCh) > 0 {
		<-pingCh
	}

	payload := make([]byte, 512)
	copy(payload, "AstraVPN-Android-Encrypted-Burst")

	var totalRTT float64
	okReplies := 0
	for seq := uint16(1); seq <= 5; seq++ {
		pkt := tun.BuildICMPEchoRequest(vip, gw, seq, payload)
		t0 := time.Now()
		vTun.InjectPacket(pkt)
		select {
		case <-pingCh:
			totalRTT += float64(time.Since(t0).Microseconds()) / 1000.0
			okReplies++
		case <-time.After(300 * time.Millisecond):
		}
	}

	avg := 0.0
	if okReplies > 0 {
		avg = totalRTT / float64(okReplies)
		a.mu.Lock()
		a.lastRTTMs = avg
		a.mu.Unlock()
	}

	rx, tx := cli.Stats()
	writeJSON(w, http.StatusOK, map[string]any{
		"replies":      okReplies,
		"avg_rtt_ms":   avg,
		"rx_bytes":     rx,
		"tx_bytes":     tx,
	})
}

func (a *AppDaemon) Close() {
	a.mu.Lock()
	cli := a.activeClient
	a.activeClient = nil
	a.mu.Unlock()
	if cli != nil {
		_ = cli.Close()
	}
}

func nonEmpty(v, fallback string) string {
	if strings.TrimSpace(v) != "" {
		return v
	}
	return fallback
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}
