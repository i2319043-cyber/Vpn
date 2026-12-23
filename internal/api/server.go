package api

import (
	"crypto/sha1"
	"embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
)

//go:embed static/*
var staticFS embed.FS

const authCookieName = "astra_admin_session"

// Server exposes the Control Plane REST API (Admin + Client Subscription API + Node Sync API)
// and the embedded Admin Management Panel.
type Server struct {
	store              *store.Store
	vpnEngine          *engine.Server
	authOff            bool
	cryptoPayAPIToken  string
	yookassaShopID     string
	yookassaSecret     string
	yookassaAPIBaseURL string
	yookassaHTTPClient *http.Client

	tokMu  sync.RWMutex
	tokens map[string]time.Time

	loginLimit *loginLimiter
	loginSem   chan struct{}
}

// NewServer creates the HTTP Control Plane server. Payment-provider credentials are read only
// from the process environment and are never persisted in store settings or returned by an API.
func NewServer(st *store.Store, vpn *engine.Server, disableAuth bool) *Server {
	return &Server{
		store:              st,
		vpnEngine:          vpn,
		authOff:            disableAuth,
		cryptoPayAPIToken:  strings.TrimSpace(os.Getenv("CRYPTO_PAY_API_TOKEN")),
		yookassaShopID:     strings.TrimSpace(os.Getenv("YOOKASSA_SHOP_ID")),
		yookassaSecret:     strings.TrimSpace(os.Getenv("YOOKASSA_SECRET_KEY")),
		yookassaAPIBaseURL: "https://api.yookassa.ru/v3",
		yookassaHTTPClient: &http.Client{Timeout: 8 * time.Second},
		tokens:             make(map[string]time.Time),
		loginLimit:         newLoginLimiter(),
		loginSem:           make(chan struct{}, loginMaxConcurrent),
	}
}

// Handler builds the HTTP router serving Admin API, Mobile Client API, Node Agent Sync API, and Static Admin UI.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()

	// 1. Public Client & Admin App Update API
	mux.HandleFunc("GET /api/client/v1/subscription/{token}", s.handleClientSubscription)
	mux.HandleFunc("POST /api/client/v1/subscription/{token}/devices/reset", s.handleClientResetDevices)
	mux.HandleFunc("GET /api/client/v1/app-update", s.handleClientAppUpdate)
	mux.HandleFunc("GET /api/admin/v1/app-update", s.handleAdminAppUpdate)

	// 1b. Self-hosted APK distribution (no GitHub / third-party dependency in production)
	mux.HandleFunc("GET /download/", s.handleDownloadApk)
	mux.HandleFunc("GET /download", s.handleDownloadApk)

	// 1c. One-tap activation page linked from the Telegram bot («🔑 Моя подписка»)
	mux.HandleFunc("GET /connect/{token}", s.handleConnectPage)
	mux.HandleFunc("GET /api/tunnel/ws", s.handleTunnelUpgrade)
	// Hidden stealth door: the real path is random per installation and is only ever handed out
	// inside the signed manifest (and in freshly built profiles). The old public path stays alive
	// below so 2.8.0 installs and cached demo profiles keep working, but nothing new points at it.
	mux.HandleFunc("GET /ws/", s.handleStealthTunnelUpgrade)
	mux.HandleFunc("GET /ws", s.handleStealthTunnelUpgrade)

	// 2. Remote VPN Node Agent Sync & Heartbeat API (used by cmd/vpn-node on secondary VPS locations)
	mux.HandleFunc("POST /api/node/v1/sync", s.handleNodeAgentSync)

	// 3. Billing, Telegram Bot & Payment Webhook endpoints (Variant 1)
	mux.HandleFunc("GET /api/billing/v1/plans", s.handleBillingPlans)
	mux.HandleFunc("POST /api/billing/v1/stars/pre-checkout", s.requireAuth(s.handleStarsPreCheckout))
	mux.HandleFunc("GET /api/billing/pricing", s.requireAuth(s.handleGetBillingPricing))
	mux.HandleFunc("PUT /api/billing/pricing", s.requireAuth(s.handleUpdateBillingPricing))
	mux.HandleFunc("GET /api/billing/v1/bank-transfer", s.requireAuth(s.handleGetBankTransferSettings))
	mux.HandleFunc("PUT /api/billing/v1/bank-transfer", s.requireAuth(s.handleUpdateBankTransferSettings))
	mux.HandleFunc("GET /api/billing/v1/user", s.requireAuth(s.handleBotUserStatus))
	mux.HandleFunc("POST /api/billing/v1/trial", s.requireAuth(s.handleBotActivateTrial))
	mux.HandleFunc("POST /api/billing/v1/promo/redeem", s.requireAuth(s.handleBotRedeemPromo))
	mux.HandleFunc("POST /api/billing/v1/orders", s.requireAuth(s.handleBotCreateOrder))
	mux.HandleFunc("POST /api/billing/v1/orders/{id}/cancel", s.requireAuth(s.handleBotCancelOrder))
	mux.HandleFunc("POST /api/billing/v1/orders/{id}/transfer-submitted", s.requireAuth(s.handleBotReportBankTransfer))
	mux.HandleFunc("POST /api/billing/v1/webhook/{provider}", s.handlePaymentWebhook)

	// 4. Admin Authentication endpoints
	mux.HandleFunc("GET /api/auth/status", s.handleAuthStatus)
	mux.HandleFunc("POST /api/auth/login", s.handleLogin)
	mux.HandleFunc("POST /api/auth/logout", s.handleLogout)

	// 5. Protected Admin Panel API endpoints
	mux.HandleFunc("GET /api/overview", s.requireAuth(s.handleOverview))
	mux.HandleFunc("GET /api/orders", s.requireAuth(s.handleAdminListOrders))
	mux.HandleFunc("POST /api/orders/{id}/bank-transfer/approve", s.requireAuth(s.handleAdminApproveBankTransfer))
	mux.HandleFunc("GET /api/promos", s.requireAuth(s.handleListPromos))
	mux.HandleFunc("POST /api/promos", s.requireAuth(s.handleCreatePromo))
	mux.HandleFunc("DELETE /api/promos/{id}", s.requireAuth(s.handleDeletePromo))
	mux.HandleFunc("GET /api/broadcasts", s.requireAuth(s.handleListBroadcasts))
	mux.HandleFunc("POST /api/broadcasts", s.requireAuth(s.handleCreateBroadcast))
	mux.HandleFunc("POST /api/broadcasts/claim", s.requireAuth(s.handleBotClaimBroadcast))
	mux.HandleFunc("GET /api/backup/export", s.requireAuth(s.handleExportBackup))
	mux.HandleFunc("GET /api/peers", s.requireAuth(s.handleListPeers))
	mux.HandleFunc("POST /api/peers", s.requireAuth(s.handleCreatePeer))
	mux.HandleFunc("PATCH /api/peers/{id}", s.requireAuth(s.handleUpdatePeer))
	mux.HandleFunc("DELETE /api/peers/{id}", s.requireAuth(s.handleDeletePeer))
	mux.HandleFunc("POST /api/peers/{id}/rotate", s.requireAuth(s.handleRotatePeer))
	mux.HandleFunc("POST /api/peers/{id}/kick", s.requireAuth(s.handleKickPeer))
	mux.HandleFunc("POST /api/peers/{id}/devices/reset", s.requireAuth(s.handleAdminResetPeerDevices))
	mux.HandleFunc("GET /api/peers/{id}/config", s.requireAuth(s.handlePeerConfig))
	mux.HandleFunc("GET /api/peers/{id}/qr.png", s.requireAuth(s.handlePeerQRPNG))

	// Multi-region Node cluster management
	mux.HandleFunc("GET /api/nodes", s.requireAuth(s.handleListNodes))
	mux.HandleFunc("POST /api/nodes", s.requireAuth(s.handleCreateNode))
	mux.HandleFunc("DELETE /api/nodes/{id}", s.requireAuth(s.handleDeleteNode))

	mux.HandleFunc("GET /api/settings", s.requireAuth(s.handleGetSettings))
	mux.HandleFunc("PUT /api/settings", s.requireAuth(s.handleUpdateSettings))
	mux.HandleFunc("POST /api/diagnostics/selftest", s.requireAuth(s.handleSelfTest))

	// Static Admin Web UI
	sub, _ := fs.Sub(staticFS, "static")
	fileServer := http.FileServer(http.FS(sub))
	mux.Handle("/", fileServer)

	return withPermissivePreviewHeaders(mux)
}

func withPermissivePreviewHeaders(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		origin := strings.TrimSpace(r.Header.Get("Origin"))
		if origin != "" {
			if !isAllowedAPIOrigin(r, origin) {
				http.Error(w, "origin not allowed", http.StatusForbidden)
				return
			}
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Access-Control-Allow-Credentials", "true")
			w.Header().Add("Vary", "Origin")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type, Authorization")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")
		}
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

// Same-origin is the default. A separately hosted operator UI can opt in through an explicit
// comma-separated ASTRAVPN_ALLOWED_ORIGINS list; arbitrary reflected origins are never trusted.
func isAllowedAPIOrigin(r *http.Request, rawOrigin string) bool {
	origin, err := url.Parse(rawOrigin)
	if err != nil || origin.Host == "" || origin.User != nil || origin.Path != "" || origin.RawQuery != "" || origin.Fragment != "" {
		return false
	}
	scheme := "http"
	if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "https"
	}
	if strings.EqualFold(origin.Scheme, scheme) && strings.EqualFold(origin.Host, r.Host) {
		return true
	}
	for _, allowed := range strings.Split(os.Getenv("ASTRAVPN_ALLOWED_ORIGINS"), ",") {
		if strings.EqualFold(strings.TrimSpace(allowed), rawOrigin) {
			return true
		}
	}
	return false
}

func (s *Server) isAuthenticated(r *http.Request) bool {
	return s.authOff || s.hasValidSession(r)
}

// hasValidSession deliberately ignores authOff. Sensitive payment callbacks must still prove
// possession of the bot's real Control Plane session even on an auth-disabled demo server.
func (s *Server) hasValidSession(r *http.Request) bool {
	token := ""
	if authHdr := r.Header.Get("Authorization"); strings.HasPrefix(authHdr, "Bearer ") {
		token = strings.TrimPrefix(authHdr, "Bearer ")
	}
	if token == "" {
		if c, err := r.Cookie(authCookieName); err == nil {
			token = c.Value
		}
	}
	if token == "" {
		return false
	}

	s.tokMu.RLock()
	exp, ok := s.tokens[token]
	s.tokMu.RUnlock()
	if !ok {
		return false
	}
	if !time.Now().Before(exp) {
		s.tokMu.Lock()
		delete(s.tokens, token)
		s.tokMu.Unlock()
		return false
	}
	return true
}

// purgeExpiredSessions removes admin sessions whose lifetime is over. Without it a token that
// is never used again (or never logged out) would stay in memory until the next restart.
func (s *Server) purgeExpiredSessions() {
	now := time.Now()
	s.tokMu.Lock()
	for tok, exp := range s.tokens {
		if !now.Before(exp) {
			delete(s.tokens, tok)
		}
	}
	s.tokMu.Unlock()
}

func (s *Server) requireAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.isAuthenticated(r) {
			writeJSON(w, http.StatusUnauthorized, map[string]any{
				"error": "authentication required",
			})
			return
		}
		next(w, r)
	}
}

// --- Client Subscription API (Android / Mobile / Desktop App) ---

func (s *Server) handleClientSubscription(w http.ResponseWriter, r *http.Request) {
	subToken := r.PathValue("token")
	s.store.UpdateLocalNodeRuntimeStats(len(s.vpnEngine.ActiveSessions()))

	deviceID := r.URL.Query().Get("device_id")
	deviceName := r.URL.Query().Get("device_name")
	platform := r.URL.Query().Get("platform")
	appVer := r.URL.Query().Get("app_version")

	if err := s.store.RegisterOrVerifyDevice(subToken, deviceID, deviceName, platform, appVer); err != nil {
		if errors.Is(err, store.ErrInvalidSubToken) {
			writeJSON(w, http.StatusNotFound, map[string]any{"error": "Код подписки не найден или устарел"})
			return
		}
		if errors.Is(err, store.ErrDeviceLimitReached) {
			writeJSON(w, http.StatusForbidden, map[string]any{"error": err.Error(), "code": "DEVICE_LIMIT_REACHED"})
			return
		}
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}

	reqHost := strings.TrimSpace(r.Header.Get("X-Forwarded-Host"))
	if idx := strings.Index(reqHost, ","); idx >= 0 {
		reqHost = strings.TrimSpace(reqHost[:idx])
	}
	if reqHost == "" {
		reqHost = strings.TrimSpace(r.Host)
	}
	isHTTPS := r.TLS != nil ||
		strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") ||
		strings.HasSuffix(reqHost, ".lhr.life") ||
		strings.HasSuffix(reqHost, ".pinggy.link") ||
		strings.HasSuffix(reqHost, ".pinggy-free.link") ||
		strings.HasSuffix(reqHost, ".pinggy.net") ||
		strings.HasSuffix(reqHost, ".serveousercontent.com") ||
		strings.HasSuffix(reqHost, ".serveo.net") ||
		strings.HasSuffix(reqHost, ".trycloudflare.com")

	manifest, err := s.store.BuildClientManifestForRequestHost(subToken, reqHost, isHTTPS)
	if err != nil {
		if errors.Is(err, store.ErrInvalidSubToken) {
			writeJSON(w, http.StatusNotFound, map[string]any{
				"error": "Код подписки не найден или устарел",
			})
			return
		}
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}

	writeJSON(w, http.StatusOK, manifest)
}

func (s *Server) handleClientResetDevices(w http.ResponseWriter, r *http.Request) {
	subToken := r.PathValue("token")
	var body struct {
		KeepCurrentDeviceID   string `json:"keep_device_id"`
		KeepCurrentDeviceName string `json:"keep_device_name"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)

	if _, err := s.store.ResetPeerDevices(subToken, ""); err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": "Подписка не найдена"})
		return
	}
	if strings.TrimSpace(body.KeepCurrentDeviceID) != "" {
		_ = s.store.RegisterOrVerifyDevice(subToken, body.KeepCurrentDeviceID, body.KeepCurrentDeviceName, "android", "")
	}
	manifest, err := s.store.BuildClientManifest(subToken)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, manifest)
}

func (s *Server) handleClientAppUpdate(w http.ResponseWriter, r *http.Request) {
	host, https := requestHostAndScheme(r)
	writeJSON(w, http.StatusOK, store.AppUpdateInfo{
		LatestVersionCode: store.CurrentAndroidVersionCode,
		LatestVersionName: store.CurrentAndroidVersionName,
		ApkDownloadURL:    store.AbsoluteAppURL(store.DefaultApkDownloadURL, host, https),
		ReleaseNotes:      "Упрощённый вход по ключу из бота, пресет банков РФ в один тап, реальный пинг смартфона и статус подписки",
	})
}

func (s *Server) handleAdminAppUpdate(w http.ResponseWriter, r *http.Request) {
	host, https := requestHostAndScheme(r)
	writeJSON(w, http.StatusOK, store.AppUpdateInfo{
		LatestVersionCode: store.CurrentAdminVersionCode,
		LatestVersionName: store.CurrentAdminVersionName,
		ApkDownloadURL:    store.AbsoluteAppURL(store.DefaultAdminApkURL, host, https),
		ReleaseNotes:      "Живые метрики без переносов текста, настройка ссылок «Продлить»/«Поддержка» и чистая коммерческая сборка без демо-кнопок",
	})
}

// requestHostAndScheme resolves the externally visible host + scheme (honouring Caddy/nginx proxies).
func requestHostAndScheme(r *http.Request) (string, bool) {
	host := strings.TrimSpace(r.Header.Get("X-Forwarded-Host"))
	if idx := strings.Index(host, ","); idx >= 0 {
		host = strings.TrimSpace(host[:idx])
	}
	if host == "" {
		host = strings.TrimSpace(r.Host)
	}
	https := r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https")
	return host, https
}

// handleDownloadApk serves the operator's own signed APKs from the `downloads/` directory so
// the commercial edition never depends on GitHub Releases (self-hosted update loop).
//
// Layout on the VPS:
//
//	./downloads/AstraVPN.apk        — client APK (commercial)
//	./downloads/AstraVPN-Admin.apk  — admin APK (commercial)
func (s *Server) handleDownloadApk(w http.ResponseWriter, r *http.Request) {
	name := strings.TrimPrefix(r.URL.Path, "/download/")
	name = strings.TrimPrefix(name, "/")
	if name == "" || name == "download" {
		writeJSON(w, http.StatusOK, map[string]any{
			"client": store.DefaultApkDownloadURL,
			"admin":  store.DefaultAdminApkURL,
		})
		return
	}
	// Only allow a flat, safe file name.
	if strings.ContainsAny(name, "/\\") || strings.Contains(name, "..") {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid file name"})
		return
	}

	dir := strings.TrimSpace(os.Getenv("ASTRAVPN_DOWNLOAD_DIR"))
	if dir == "" {
		dir = "downloads"
	}
	filePath := filepath.Join(dir, name)
	st, err := os.Stat(filePath)
	if err != nil || st.IsDir() {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": "APK не найден на сервере"})
		return
	}

	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=%q", name))
	w.Header().Set("Content-Length", fmt.Sprintf("%d", st.Size()))
	http.ServeFile(w, r, filePath)
}

func (s *Server) handleAdminResetPeerDevices(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var body struct {
		DeviceID string `json:"device_id"`
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	s.vpnEngine.KickPeer(id, "devices unbound by administrator")
	p, err := s.store.ResetPeerDevices(id, body.DeviceID)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"peer": s.toPeerView(p)})
}

// --- Remote VPN Node Agent Sync & Traffic Accounting API ---

type nodeSyncRequest struct {
	PublicKeyHex   string               `json:"public_key_hex"`
	Endpoint       string               `json:"endpoint"`
	ActiveSessions int                  `json:"active_sessions"`
	TrafficDeltas  map[string][2]uint64 `json:"traffic_deltas,omitempty"` // peerID -> [rxDelta, txDelta]
}

func (s *Server) handleNodeAgentSync(w http.ResponseWriter, r *http.Request) {
	authHdr := r.Header.Get("Authorization")
	if !strings.HasPrefix(authHdr, "Bearer ") {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "missing bearer agent token"})
		return
	}
	agentToken := strings.TrimSpace(strings.TrimPrefix(authHdr, "Bearer "))

	r.Body = http.MaxBytesReader(w, r.Body, 4<<20)
	var req nodeSyncRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid sync request"})
		return
	}

	// The store verifies this agent's bearer token before applying its traffic deltas,
	// atomically with the heartbeat so unauthenticated callers cannot consume quota.
	node, peers, settings, err := s.store.AuthenticateNodeAgentWithTrafficDeltas(
		agentToken,
		req.PublicKeyHex,
		req.Endpoint,
		req.ActiveSessions,
		req.TrafficDeltas,
	)
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": err.Error()})
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"node_id":     node.ID,
		"node_name":   node.Name,
		"subnet_cidr": settings.SubnetCIDR,
		"mtu":         settings.MTU,
		"peers":       peers,
	})
}

// --- Admin Auth & Overview ---

func (s *Server) handleAuthStatus(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"authenticated": s.isAuthenticated(r),
		"auth_disabled": s.authOff,
	})
}

func (s *Server) handleLogin(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 8<<10)
	var body struct {
		Password string `json:"password"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid request body"})
		return
	}

	key := loginClientKey(r)
	if ok, retry := s.loginLimit.allow(key); !ok {
		w.Header().Set("Retry-After", strconv.Itoa(int(retry.Seconds())+1))
		writeJSON(w, http.StatusTooManyRequests, map[string]any{
			"error": "Слишком много неудачных попыток входа. Повторите позже.",
		})
		return
	}
	// Bound the number of simultaneous (deliberately slow) password hashes.
	select {
	case s.loginSem <- struct{}{}:
		defer func() { <-s.loginSem }()
	default:
		w.Header().Set("Retry-After", "2")
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"error": "Сервер занят, повторите вход через пару секунд"})
		return
	}

	if !s.store.VerifyAdminPassword(body.Password) {
		s.loginLimit.fail(key)
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "Неверный пароль администратора"})
		return
	}
	s.loginLimit.success(key)

	tok, err := crypto.GenerateTokenBase64(24)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "token error"})
		return
	}
	exp := time.Now().Add(7 * 24 * time.Hour)
	s.purgeExpiredSessions()
	s.tokMu.Lock()
	s.tokens[tok] = exp
	s.tokMu.Unlock()

	http.SetCookie(w, &http.Cookie{
		Name:     authCookieName,
		Value:    tok,
		Path:     "/",
		Expires:  exp,
		HttpOnly: true,
		Secure:   requestIsHTTPS(r),
		SameSite: http.SameSiteLaxMode,
	})
	writeJSON(w, http.StatusOK, map[string]any{
		"authenticated": true,
		"token":         tok,
	})
}

func (s *Server) handleLogout(w http.ResponseWriter, r *http.Request) {
	if c, err := r.Cookie(authCookieName); err == nil {
		s.tokMu.Lock()
		delete(s.tokens, c.Value)
		s.tokMu.Unlock()
	}
	http.SetCookie(w, &http.Cookie{
		Name:     authCookieName,
		Value:    "",
		Path:     "/",
		MaxAge:   -1,
		HttpOnly: true,
		Secure:   requestIsHTTPS(r),
		SameSite: http.SameSiteLaxMode,
	})
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleOverview(w http.ResponseWriter, r *http.Request) {
	settings := s.store.GetSettings()
	peers := s.store.ListPeers()
	sessions := s.vpnEngine.ActiveSessions()
	s.store.UpdateLocalNodeRuntimeStats(len(sessions))
	nodes := s.store.ListNodes()

	ifName, tunMode, startedAt := s.vpnEngine.InterfaceInfo()
	engineRx, engineTx := s.vpnEngine.TotalTraffic()

	var totalHistoricalRx, totalHistoricalTx uint64
	enabledCount := 0
	for _, p := range peers {
		totalHistoricalRx += p.BytesRx
		totalHistoricalTx += p.BytesTx
		if p.Enabled {
			enabledCount++
		}
	}

	orders, revenueRUB := s.store.ListOrders()

	var mem runtime.MemStats
	runtime.ReadMemStats(&mem)
	ramAllocMB := float64(mem.Alloc) / (1024 * 1024)
	ramSysMB := float64(mem.Sys) / (1024 * 1024)

	writeJSON(w, http.StatusOK, map[string]any{
		"server_name":         settings.ServerName,
		"public_endpoint":     settings.PublicEndpoint,
		"public_tls_endpoint": settings.PublicTLSEndpoint,
		"listen_udp":          s.vpnEngine.UDPAddr(),
		"listen_tls":          s.vpnEngine.TLSAddr(),
		"storage_engine":      s.store.StorageEngine(),
		"subnet_cidr":         settings.SubnetCIDR,
		"server_public_key":   settings.PublicKeyHex,
		"mtu":                 settings.MTU,
		"obfuscation":         settings.Obfuscation,
		"tun_interface":       ifName,
		"tun_mode":            tunMode,
		"started_at":          startedAt,
		"uptime_seconds":      int64(time.Since(startedAt).Seconds()),
		"cpu_cores":           runtime.NumCPU(),
		"goroutines":          runtime.NumGoroutine(),
		"ram_alloc_mb":        ramAllocMB,
		"ram_sys_mb":          ramSysMB,
		"total_peers":         len(peers),
		"enabled_peers":       enabledCount,
		"total_nodes":         len(nodes),
		"nodes":               nodes,
		"total_orders":        len(orders),
		"total_revenue_rub":   revenueRUB,
		"active_sessions":     len(sessions),
		"sessions":            sessions,
		"engine_rx_bytes":     engineRx,
		"engine_tx_bytes":     engineTx,
		"all_time_rx_bytes":   totalHistoricalRx,
		"all_time_tx_bytes":   totalHistoricalTx,
		"telemetry":           s.vpnEngine.TelemetryHistory(),
		"events":              s.vpnEngine.RecentEvents(),
	})
}

type peerView struct {
	ID                string              `json:"id"`
	SubscriptionToken string              `json:"subscription_token"`
	ShortIDHex        string              `json:"short_id_hex"`
	Name              string              `json:"name"`
	Email             string              `json:"email,omitempty"`
	Note              string              `json:"note,omitempty"`
	AssignedIP        string              `json:"assigned_ip"`
	PublicKeyHex      string              `json:"public_key_hex"`
	Enabled           bool                `json:"enabled"`
	Allowed           bool                `json:"allowed"`
	BlockReason       string              `json:"block_reason,omitempty"`
	TrafficLimitGB    float64             `json:"traffic_limit_gb"`
	ExpiresAt         *time.Time          `json:"expires_at,omitempty"`
	BytesRx           uint64              `json:"bytes_rx"`
	BytesTx           uint64              `json:"bytes_tx"`
	CreatedAt         time.Time           `json:"created_at"`
	LastHandshakeAt   *time.Time          `json:"last_handshake_at,omitempty"`
	LastEndpoint      string              `json:"last_endpoint,omitempty"`
	MorphingEnabled   bool                `json:"morphing_enabled"`
	MaxDevices        int                 `json:"max_devices"`
	DevicesUsed       int                 `json:"devices_used"`
	Devices           []store.PeerDevice  `json:"devices,omitempty"`
	Online            bool                `json:"online"`
	ActiveSession     *engine.SessionInfo `json:"active_session,omitempty"`
}

func (s *Server) toPeerView(p *store.Peer) peerView {
	allowed, reason := p.IsAllowed()
	var (
		online bool
		sess   *engine.SessionInfo
	)
	if s.vpnEngine != nil {
		online, sess = s.vpnEngine.IsPeerOnline(p.ID)
	}
	maxD := p.MaxDevices
	if maxD <= 0 {
		maxD = 3
	}
	return peerView{
		ID:                p.ID,
		SubscriptionToken: p.SubscriptionToken,
		ShortIDHex:        p.ShortIDHex,
		Name:              p.Name,
		Email:             p.Email,
		Note:              p.Note,
		AssignedIP:        p.AssignedIP,
		PublicKeyHex:      p.PublicKeyHex,
		Enabled:           p.Enabled,
		Allowed:           allowed,
		BlockReason:       reason,
		TrafficLimitGB:    p.TrafficLimitGB,
		ExpiresAt:         p.ExpiresAt,
		BytesRx:           p.BytesRx,
		BytesTx:           p.BytesTx,
		CreatedAt:         p.CreatedAt,
		LastHandshakeAt:   p.LastHandshakeAt,
		LastEndpoint:      p.LastEndpoint,
		MorphingEnabled:   p.MorphingEnabled,
		MaxDevices:        maxD,
		DevicesUsed:       len(p.Devices),
		Devices:           p.Devices,
		Online:            online,
		ActiveSession:     sess,
	}
}

func (s *Server) handleListPeers(w http.ResponseWriter, r *http.Request) {
	peers := s.store.ListPeers()
	views := make([]peerView, 0, len(peers))
	for _, p := range peers {
		views = append(views, s.toPeerView(p))
	}
	writeJSON(w, http.StatusOK, map[string]any{"peers": views})
}

func (s *Server) handleCreatePeer(w http.ResponseWriter, r *http.Request) {
	var req store.CreatePeerRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	p, err := s.store.CreatePeer(req)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"peer": s.toPeerView(p)})
}

func (s *Server) handleUpdatePeer(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var req store.UpdatePeerRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	p, err := s.store.UpdatePeer(id, req)
	if err != nil {
		status := http.StatusBadRequest
		if errors.Is(err, store.ErrPeerNotFound) {
			status = http.StatusNotFound
		}
		writeJSON(w, status, map[string]any{"error": err.Error()})
		return
	}
	if allowed, reason := p.IsAllowed(); !allowed {
		s.vpnEngine.KickPeer(p.ID, reason)
	}
	writeJSON(w, http.StatusOK, map[string]any{"peer": s.toPeerView(p)})
}

func (s *Server) handleDeletePeer(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.vpnEngine.KickPeer(id, "peer deleted by administrator")
	if err := s.store.DeletePeer(id); err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleRotatePeer(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.vpnEngine.KickPeer(id, "cryptographic keys rotated")
	p, err := s.store.RotatePeerKeys(id)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"peer": s.toPeerView(p)})
}

func (s *Server) handleKickPeer(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.vpnEngine.KickPeer(id, "disconnected from admin panel")
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handlePeerConfig(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	nodeID := r.URL.Query().Get("node_id")
	if nodeID == "" {
		nodeID = "node_local"
	}
	peer, err := s.store.GetPeer(id)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	cfg, err := s.store.ExportClientProfileForNode(id, nodeID)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	uri, err := cfg.ToAstraURI()
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": err.Error()})
		return
	}
	prettyJSON, _ := json.MarshalIndent(cfg, "", "  ")

	scheme := "http"
	reqHost := strings.TrimSpace(r.Header.Get("X-Forwarded-Host"))
	if idx := strings.Index(reqHost, ","); idx >= 0 {
		reqHost = strings.TrimSpace(reqHost[:idx])
	}
	if reqHost == "" {
		reqHost = strings.TrimSpace(r.Host)
	}
	if r.TLS != nil ||
		strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") ||
		strings.HasSuffix(reqHost, ".lhr.life") ||
		strings.HasSuffix(reqHost, ".pinggy.link") ||
		strings.HasSuffix(reqHost, ".pinggy-free.link") ||
		strings.HasSuffix(reqHost, ".pinggy.net") ||
		strings.HasSuffix(reqHost, ".serveousercontent.com") ||
		strings.HasSuffix(reqHost, ".serveo.net") ||
		strings.HasSuffix(reqHost, ".trycloudflare.com") {
		scheme = "https"
	}
	if reqHost != "" && (strings.HasPrefix(cfg.TLSEndpoint, "wss://") || strings.HasPrefix(cfg.TLSEndpoint, "ws://") || strings.HasSuffix(cfg.ServerEndpoint, ":9")) {
		wsScheme := "ws"
		if scheme == "https" || strings.HasPrefix(cfg.TLSEndpoint, "wss://") {
			wsScheme = "wss"
		}
		// Advertise the SECRET path, never the public one: a profile that names /api/tunnel/ws
		// hands DPI the exact URL to fingerprint.
		tunnelPath := strings.TrimSpace(s.store.GetSettings().WSTunnelPath)
		if tunnelPath == "" {
			tunnelPath = "/api/tunnel/ws" // legacy fallback: no secret configured
		}
		if !strings.HasPrefix(tunnelPath, "/") {
			tunnelPath = "/" + tunnelPath
		}
		cfg.TLSEndpoint = fmt.Sprintf("%s://%s%s", wsScheme, reqHost, tunnelPath)
	}
	// Rebuild AFTER the endpoint rewrite: otherwise the profile handed to the client still
	// carries the pre-rewrite address (previously it even carried the public tunnel path).
	if u, err := cfg.ToAstraURI(); err == nil {
		uri = u
	}
	prettyJSON, _ = json.MarshalIndent(cfg, "", "  ")
	subURL := fmt.Sprintf("%s://%s/api/client/v1/subscription/%s", scheme, reqHost, peer.SubscriptionToken)

	qrDataURL, _ := GenerateQRBase64PNG(subURL)

	writeJSON(w, http.StatusOK, map[string]any{
		"profile":            cfg,
		"subscription_token": peer.SubscriptionToken,
		"subscription_url":   subURL,
		"qr_data_url":        qrDataURL,
		"astra_uri":          uri,
		"config_json":        string(prettyJSON),
		"cli_command":        "./bin/vpn-client --uri '" + uri + "'",
	})
}

// --- Multi-Server Cluster Nodes Handlers ---

func (s *Server) handleListNodes(w http.ResponseWriter, r *http.Request) {
	s.store.UpdateLocalNodeRuntimeStats(len(s.vpnEngine.ActiveSessions()))
	writeJSON(w, http.StatusOK, map[string]any{
		"nodes": s.store.ListNodes(),
	})
}

func (s *Server) handleCreateNode(w http.ResponseWriter, r *http.Request) {
	var req store.RegisterNodeRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	node, privHex, err := s.store.CreateNode(req)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}

	scheme := "http"
	if r.TLS != nil {
		scheme = "https"
	}
	controlURL := fmt.Sprintf("%s://%s", scheme, r.Host)
	deployCmd := fmt.Sprintf(
		"sudo ./bin/vpn-node --control-url '%s' --agent-token '%s' --udp 0.0.0.0:51820 --public-endpoint '%s'",
		controlURL, node.AgentToken, node.Endpoint,
	)
	if privHex != "" {
		deployCmd += fmt.Sprintf(" --private-key '%s'", privHex)
	}

	writeJSON(w, http.StatusCreated, map[string]any{
		"node":           node,
		"private_key":    privHex,
		"deploy_command": deployCmd,
	})
}

func (s *Server) handleDeleteNode(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := s.store.DeleteNode(id); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleGetSettings(w http.ResponseWriter, r *http.Request) {
	st := s.store.GetSettings()
	writeJSON(w, http.StatusOK, map[string]any{
		"server_name":         st.ServerName,
		"public_endpoint":     st.PublicEndpoint,
		"public_tls_endpoint": st.PublicTLSEndpoint,
		"listen_udp":          st.ListenUDP,
		"subnet_cidr":         st.SubnetCIDR,
		"dns_servers":         st.DNSServers,
		"mtu":                 st.MTU,
		"public_key_hex":      st.PublicKeyHex,
		"obfuscation":         st.Obfuscation,
		"bot_renew_url":       st.BotRenewURL,
		"support_url":         st.SupportURL,
		"privacy_url":         st.PrivacyURL,
	})
}

func (s *Server) handleUpdateSettings(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ServerName        string   `json:"server_name"`
		PublicEndpoint    string   `json:"public_endpoint"`
		PublicTLSEndpoint string   `json:"public_tls_endpoint"`
		DNSServers        []string `json:"dns_servers"`
		MTU               int      `json:"mtu"`
		Obfuscation       *bool    `json:"obfuscation"`
		NewPassword       string   `json:"new_password"`
		BotRenewURL       *string  `json:"bot_renew_url,omitempty"`
		SupportURL        *string  `json:"support_url,omitempty"`
		PrivacyURL        *string  `json:"privacy_url,omitempty"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	obfuscation := true
	if body.Obfuscation != nil {
		obfuscation = *body.Obfuscation
	}
	st, err := s.store.UpdateSettings(
		body.ServerName,
		body.PublicEndpoint,
		body.DNSServers,
		body.MTU,
		obfuscation,
		body.NewPassword,
		body.PublicTLSEndpoint,
	)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	if body.BotRenewURL != nil || body.SupportURL != nil || body.PrivacyURL != nil {
		_ = s.store.UpdateClientLinks(body.BotRenewURL, body.SupportURL, body.PrivacyURL)
		st = s.store.GetSettings()
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"server_name":         st.ServerName,
		"public_endpoint":     st.PublicEndpoint,
		"public_tls_endpoint": st.PublicTLSEndpoint,
		"dns_servers":         st.DNSServers,
		"mtu":                 st.MTU,
		"obfuscation":         st.Obfuscation,
		"bot_renew_url":       st.BotRenewURL,
		"support_url":         st.SupportURL,
		"privacy_url":         st.PrivacyURL,
	})
}

func (s *Server) handleSelfTest(w http.ResponseWriter, r *http.Request) {
	var body struct {
		PeerID    string `json:"peer_id"`
		Transport string `json:"transport"` // "udp" or "tls"
	}
	_ = json.NewDecoder(r.Body).Decode(&body)
	if body.Transport == "" {
		body.Transport = "udp"
	}

	report, err := s.vpnEngine.RunSelfTestWithTransport(body.PeerID, body.Transport)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"report": report})
}

func (s *Server) handleListPromos(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"promos": s.store.ListPromoCodes(),
	})
}

func (s *Server) handleCreatePromo(w http.ResponseWriter, r *http.Request) {
	var req store.CreatePromoRequest
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	pr, err := s.store.CreatePromoCode(req)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"promo": pr})
}

func (s *Server) handleDeletePromo(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := s.store.DeletePromoCode(id); err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) handleBotRedeemPromo(w http.ResponseWriter, r *http.Request) {
	var body struct {
		TelegramUserID int64  `json:"telegram_user_id"`
		Username       string `json:"username"`
		DisplayName    string `json:"display_name"`
		Code           string `json:"code"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	peer, promo, err := s.store.RedeemPromoCode(body.TelegramUserID, body.Username, body.DisplayName, body.Code)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"peer":  s.toPeerView(peer),
		"promo": promo,
	})
}

func (s *Server) handleListBroadcasts(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"broadcasts": s.store.ListBroadcastTasks(),
	})
}

func (s *Server) handleCreateBroadcast(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Message string `json:"message"`
	}
	if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid JSON body"})
		return
	}
	bc, tgIDs, err := s.store.CreateBroadcastTask(body.Message)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"broadcast":    bc,
		"telegram_ids": tgIDs,
	})
}

func (s *Server) handleBotClaimBroadcast(w http.ResponseWriter, r *http.Request) {
	bc, tgIDs := s.store.ClaimPendingBroadcast()
	writeJSON(w, http.StatusOK, map[string]any{
		"broadcast":    bc,
		"telegram_ids": tgIDs,
	})
}

func (s *Server) handleExportBackup(w http.ResponseWriter, r *http.Request) {
	raw, err := s.store.ExportBackupSnapshot()
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": err.Error()})
		return
	}
	filename := fmt.Sprintf("astravpn-backup-%s.json", time.Now().UTC().Format("20060102-150405"))
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=%q", filename))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(raw)
}

// handleStealthTunnelUpgrade serves the tunnel only on the secret path advertised in the
// manifest. Anything else on the /api/tunnel/ws/ prefix is a flat 404, identical to a mistyped
// static file — no hint that a tunnel exists here.
func (s *Server) handleStealthTunnelUpgrade(w http.ResponseWriter, r *http.Request) {
	secret := strings.TrimSpace(s.store.GetSettings().WSTunnelPath)
	if secret == "" || !strings.HasPrefix(secret, "/") {
		http.NotFound(w, r)
		return
	}
	// Compare path only; the random token in it is the access control.
	reqPath := r.URL.Path
	if len(reqPath) > 1 && strings.HasSuffix(reqPath, "/") {
		reqPath = strings.TrimSuffix(reqPath, "/")
	}
	if !strings.EqualFold(reqPath, secret) {
		http.NotFound(w, r)
		return
	}
	s.handleTunnelUpgrade(w, r)
}

func (s *Server) handleTunnelUpgrade(w http.ResponseWriter, r *http.Request) {
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "hijack not supported", http.StatusInternalServerError)
		return
	}
	wsKey := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	rawConn, rw, err := hj.Hijack()
	if err != nil {
		return
	}

	acceptHash := computeWSAccept(wsKey)
	respHdr := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n"
	if acceptHash != "" {
		respHdr += "Sec-WebSocket-Accept: " + acceptHash + "\r\n"
	}
	respHdr += "\r\n"

	if _, err := rw.WriteString(respHdr); err != nil {
		_ = rawConn.Close()
		return
	}
	if err := rw.Flush(); err != nil {
		_ = rawConn.Close()
		return
	}

	s.vpnEngine.ServeHijackedStream(rawConn)
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func computeWSAccept(secKey string) string {
	if secKey == "" {
		return ""
	}
	const magic = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	sum := sha1.Sum([]byte(secKey + magic))
	return base64.StdEncoding.EncodeToString(sum[:])
}
