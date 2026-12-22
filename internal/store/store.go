package store

import (
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/crypto"
)

var (
	ErrPeerNotFound            = errors.New("peer not found")
	ErrNodeNotFound            = errors.New("vpn node not found")
	ErrOrderNotFound           = errors.New("payment order not found")
	ErrOrderNotPending         = errors.New("payment order is not pending")
	ErrOrderProviderMismatch   = errors.New("payment order provider does not match")
	ErrOrderNotOwned           = errors.New("payment order does not belong to this Telegram user")
	ErrBankTransferUnavailable = errors.New("bank transfer is not configured")
	ErrTrialAlreadyUsed        = errors.New("пробный период уже активирован для этого Telegram-аккаунта")
	ErrDeviceLimitReached      = errors.New("превышен лимит устройств на подписку (отвяжите старое устройство в профиле или Telegram-боте)")
	ErrInvalidSubToken         = errors.New("subscription token not found")
	ErrSubnetExhausted         = errors.New("VPN IPv4 subnet address pool exhausted")
)

// VPNNode describes a VPN data-plane server location (local primary node or remote VPS agent).
type VPNNode struct {
	ID              string    `json:"id"`
	Name            string    `json:"name"`                   // e.g., "Netherlands #1 (Amsterdam)"
	Region          string    `json:"region"`                 // e.g., "Amsterdam, NL"
	CountryCode     string    `json:"country_code"`           // ISO 2-letter code, e.g., "NL", "DE", "SE", "US"
	Endpoint        string    `json:"endpoint"`               // Public UDP host:port for clients, e.g. "185.x.x.x:51820"
	TLSEndpoint     string    `json:"tls_endpoint,omitempty"` // Fallback TCP/TLS host:port (Variant 3 DPI bypass), e.g. "185.x.x.x:443"
	PublicKeyHex    string    `json:"public_key_hex"`
	AgentToken      string    `json:"agent_token,omitempty"` // Secret token used by remote vpn-node agent to sync & report
	IsLocal         bool      `json:"is_local"`              // True for the embedded local engine
	Status          string    `json:"status"`                // "online", "standby", "offline"
	ActiveSessions  int       `json:"active_sessions"`
	LoadPercent     int       `json:"load_percent"`
	LatencyMs       int       `json:"latency_ms"`
	LastHeartbeatAt time.Time `json:"last_heartbeat_at"`
	CreatedAt       time.Time `json:"created_at"`
}

// PeerDevice tracks a registered smartphone/computer bound to a user's subscription.
type PeerDevice struct {
	DeviceID   string    `json:"device_id"`
	DeviceName string    `json:"device_name"`
	Platform   string    `json:"platform"`
	AppVersion string    `json:"app_version,omitempty"`
	FirstSeen  time.Time `json:"first_seen"`
	LastSeen   time.Time `json:"last_seen"`
}

// Peer represents a provisioned VPN user/subscription with cryptographic credentials and limits.
type Peer struct {
	ID                string       `json:"id"`
	SubscriptionToken string       `json:"subscription_token"` // Token entered in Android/iOS/Desktop client app (e.g. "sub_...")
	TelegramUserID    int64        `json:"telegram_user_id,omitempty"`
	TelegramUsername  string       `json:"telegram_username,omitempty"`
	TrialUsed         bool         `json:"trial_used,omitempty"`
	MaxDevices        int          `json:"max_devices"` // Default 3 simultaneous bound devices per subscription
	Devices           []PeerDevice `json:"devices,omitempty"`
	ShortIDHex        string       `json:"short_id_hex"` // 8-byte hex (16 chars) used in HandshakeInit
	Name              string       `json:"name"`
	Email             string       `json:"email,omitempty"`
	Note              string       `json:"note,omitempty"`
	AssignedIP        string       `json:"assigned_ip"`
	PrivateKeyHex     string       `json:"private_key_hex"`
	PublicKeyHex      string       `json:"public_key_hex"`
	PresharedKeyHex   string       `json:"preshared_key_hex"`
	Enabled           bool         `json:"enabled"`
	ManuallyBlocked   bool         `json:"manually_blocked,omitempty"`
	TrafficLimitGB    float64      `json:"traffic_limit_gb"` // 0 = unlimited
	ExpiresAt         *time.Time   `json:"expires_at,omitempty"`
	// PlanID / PlanName let the client show a Trial / Pro / Max badge without a second request.
	// Empty for peers created by hand from the Admin Panel — those are treated as "manual".
	PlanID      string `json:"plan_id,omitempty"`
	PlanName    string `json:"plan_name,omitempty"`
	PlanIsTrial bool   `json:"plan_is_trial,omitempty"`
	// TrafficPeriodStart is the first day of the monthly billing window the counters belong to.
	// When a new window starts the server zeroes BytesRx/BytesTx, so "осталось ГБ" is per month.
	TrafficPeriodStart *time.Time `json:"traffic_period_start,omitempty"`
	BytesRx            uint64     `json:"bytes_rx"`
	BytesTx            uint64     `json:"bytes_tx"`
	CreatedAt          time.Time  `json:"created_at"`
	LastHandshakeAt    *time.Time `json:"last_handshake_at,omitempty"`
	LastEndpoint       string     `json:"last_endpoint,omitempty"`
	MorphingEnabled    bool       `json:"morphing_enabled"`
}

// ShortIDBytes returns the 8-byte identifier used on the wire.
func (p *Peer) ShortIDBytes() ([8]byte, error) {
	var out [8]byte
	b, err := hex.DecodeString(p.ShortIDHex)
	if err != nil || len(b) != 8 {
		return out, errors.New("invalid peer short_id_hex")
	}
	copy(out[:], b)
	return out, nil
}

// IsAllowed checks whether the peer is enabled, not expired, and within its traffic quota.
func (p *Peer) IsAllowed() (bool, string) {
	if !p.Enabled || p.ManuallyBlocked {
		return false, "peer is disabled"
	}
	if p.ExpiresAt != nil && time.Now().After(*p.ExpiresAt) {
		return false, "subscription expired"
	}
	if p.TrafficLimitGB > 0 {
		limitBytes := uint64(p.TrafficLimitGB * 1024 * 1024 * 1024)
		if p.BytesRx+p.BytesTx >= limitBytes {
			return false, "traffic quota exceeded"
		}
	}
	return true, ""
}

// ServerSettings holds persistent Control Plane & Primary Node settings.
type ServerSettings struct {
	ServerName        string `json:"server_name"`
	CountryCode       string `json:"country_code"`
	Region            string `json:"region"`
	PublicEndpoint    string `json:"public_endpoint"`     // e.g., "vpn.example.com:51820" (UDP)
	PublicTLSEndpoint string `json:"public_tls_endpoint"` // e.g., "vpn.example.com:8443" (TCP/TLS fallback)
	// DirectTLSEndpoint keeps the real host:8443 while the demo stand points PublicTLSEndpoint at
	// a ws:// bridge, so a later settings update never silently disables the TLS rung.
	DirectTLSEndpoint string   `json:"direct_tls_endpoint,omitempty"`
	ListenUDP         string   `json:"listen_udp"`  // e.g., "0.0.0.0:51820"
	ListenTLS         string   `json:"listen_tls"`  // e.g., "0.0.0.0:8443"
	SubnetCIDR        string   `json:"subnet_cidr"` // e.g., "10.8.0.1/24"
	DNSServers        []string `json:"dns_servers"`
	MTU               int      `json:"mtu"`
	PrivateKeyHex     string   `json:"private_key_hex"`
	PublicKeyHex      string   `json:"public_key_hex"`
	AdminPassHashHex  string   `json:"admin_pass_hash_hex"`
	WebhookSecret     string   `json:"webhook_secret,omitempty"`
	// WSTunnelPath is the secret, non-guessable URL the WebSocket tunnel hides behind.
	// A fixed /api/tunnel/ws is a signature: one probe and the path is known. A random path on
	// a real domain looks like any other application endpoint.
	WSTunnelPath   string               `json:"ws_tunnel_path,omitempty"`
	BotRenewURL    string               `json:"bot_renew_url,omitempty"`
	SupportURL     string               `json:"support_url,omitempty"`
	PrivacyURL     string               `json:"privacy_url,omitempty"`
	BillingPricing BillingPricing       `json:"billing_pricing,omitempty"`
	BankTransfer   BankTransferSettings `json:"bank_transfer,omitempty"`
	Obfuscation    bool                 `json:"obfuscation"`
}

type persistedState struct {
	Settings   ServerSettings            `json:"settings"`
	Peers      map[string]*Peer          `json:"peers"`
	Nodes      map[string]*VPNNode       `json:"nodes,omitempty"`
	Orders     map[string]*PaymentOrder  `json:"orders,omitempty"`
	Promos     map[string]*PromoCode     `json:"promos,omitempty"`
	Broadcasts map[string]*BroadcastTask `json:"broadcasts,omitempty"`
}

// ClientProfileConfig is the portable JSON/AstraURI config exported for a specific server location.
type ClientProfileConfig struct {
	Version         int      `json:"version"`
	ProfileName     string   `json:"profile_name"`
	NodeID          string   `json:"node_id,omitempty"`
	NodeName        string   `json:"node_name,omitempty"`
	CountryCode     string   `json:"country_code,omitempty"`
	ServerEndpoint  string   `json:"server_endpoint"`        // Primary fast UDP endpoint
	TLSEndpoint     string   `json:"tls_endpoint,omitempty"` // Fallback TCP/TLS 443/8443 endpoint for strict networks
	ServerPublicKey string   `json:"server_public_key"`
	PeerShortID     string   `json:"peer_short_id"`
	ClientPrivKey   string   `json:"client_private_key"`
	PresharedKey    string   `json:"preshared_key"`
	AssignedIP      string   `json:"assigned_ip"`
	SubnetPrefix    int      `json:"subnet_prefix"`
	DNS             []string `json:"dns"`
	MTU             int      `json:"mtu"`
	Morphing        bool     `json:"morphing"`
}

// ToAstraURI encodes the profile into a compact shareable `astra://...` link.
func (c *ClientProfileConfig) ToAstraURI() (string, error) {
	raw, err := json.Marshal(c)
	if err != nil {
		return "", err
	}
	encoded := base64.RawURLEncoding.EncodeToString(raw)
	tag := c.ProfileName
	if c.NodeName != "" {
		tag = c.NodeName + "-" + c.ProfileName
	}
	return fmt.Sprintf("astra://%s#%s", encoded, strings.ReplaceAll(tag, " ", "_")), nil
}

// ParseAstraURI decodes an `astra://...` link back into a ClientProfileConfig.
func ParseAstraURI(uri string) (*ClientProfileConfig, error) {
	trimmed := strings.TrimSpace(uri)
	if !strings.HasPrefix(trimmed, "astra://") {
		return nil, errors.New("URI must start with astra://")
	}
	body := strings.TrimPrefix(trimmed, "astra://")
	if idx := strings.IndexByte(body, '#'); idx >= 0 {
		body = body[:idx]
	}
	raw, err := base64.RawURLEncoding.DecodeString(body)
	if err != nil {
		return nil, fmt.Errorf("decode base64 payload: %w", err)
	}
	var cfg ClientProfileConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return nil, fmt.Errorf("unmarshal profile JSON: %w", err)
	}
	return &cfg, nil
}

// ClientNodeOption represents a selectable server location inside the Android / Mobile Client App.
type ClientNodeOption struct {
	ID           string              `json:"id"`
	Name         string              `json:"name"`
	Region       string              `json:"region"`
	CountryCode  string              `json:"country_code"`
	Status       string              `json:"status"`
	LoadPercent  int                 `json:"load_percent"`
	LatencyMs    int                 `json:"latency_ms"`
	AstraURI     string              `json:"astra_uri"`
	TunnelConfig ClientProfileConfig `json:"tunnel_config"`
}

// AppUpdateInfo advertises the latest Android APK version so clients can self-update outside Google Play.
type AppUpdateInfo struct {
	LatestVersionCode int    `json:"latest_version_code"`
	LatestVersionName string `json:"latest_version_name"`
	ApkDownloadURL    string `json:"apk_download_url"`
	ReleaseNotes      string `json:"release_notes"`
}

// ClientSubscriptionManifest is returned by the Client API (`GET /api/client/v1/subscription/{token}`)
// when the user logs into the Android app using their Subscription Token.
type ClientSubscriptionManifest struct {
	SubscriptionToken string             `json:"subscription_token"`
	UserName          string             `json:"user_name"`
	Allowed           bool               `json:"allowed"`
	BlockReason       string             `json:"block_reason,omitempty"`
	AssignedIP        string             `json:"assigned_ip"`
	TrafficUsedBytes  uint64             `json:"traffic_used_bytes"`
	TrafficLimitBytes uint64             `json:"traffic_limit_bytes"` // 0 = unlimited
	TrafficResetAt    *time.Time         `json:"traffic_reset_at,omitempty"`
	PlanID            string             `json:"plan_id,omitempty"`
	PlanName          string             `json:"plan_name,omitempty"`
	PlanIsTrial       bool               `json:"plan_is_trial,omitempty"`
	ExpiresAt         *time.Time         `json:"expires_at,omitempty"`
	MaxDevices        int                `json:"max_devices"`
	DevicesUsed       int                `json:"devices_used"`
	Devices           []PeerDevice       `json:"devices,omitempty"`
	BotRenewURL       string             `json:"bot_renew_url,omitempty"`
	SupportURL        string             `json:"support_url,omitempty"`
	PrivacyURL        string             `json:"privacy_url,omitempty"`
	AppUpdate         AppUpdateInfo      `json:"app_update"`
	RecommendedNodeID string             `json:"recommended_node_id"`
	Nodes             []ClientNodeOption `json:"nodes"`
	// WSEndpoint is the stealth WebSocket tunnel (wss://host/ws/<random>). Empty when the
	// operator has not enabled it. Clients use it as the last-resort fallback: it survives
	// networks that kill both UDP and non-standard TLS ports, because it is ordinary HTTPS.
	WSEndpoint string `json:"ws_endpoint,omitempty"`
}

// NodeSyncPeer is the minimal cryptographic record sent to remote VPN node agents (`cmd/vpn-node`).
type NodeSyncPeer struct {
	ID              string     `json:"id"`
	ShortIDHex      string     `json:"short_id_hex"`
	Name            string     `json:"name"`
	AssignedIP      string     `json:"assigned_ip"`
	PublicKeyHex    string     `json:"public_key_hex"`
	PresharedKeyHex string     `json:"preshared_key_hex"`
	Enabled         bool       `json:"enabled"`
	TrafficLimitGB  float64    `json:"traffic_limit_gb"`
	ExpiresAt       *time.Time `json:"expires_at,omitempty"`
	BytesRx         uint64     `json:"bytes_rx"`
	BytesTx         uint64     `json:"bytes_tx"`
	MorphingEnabled bool       `json:"morphing_enabled"`
}

// Store provides thread-safe management and transactional SQLite WAL (or JSON) persistence of settings, peers, nodes, and orders.
type Store struct {
	mu           sync.RWMutex
	filePath     string
	db           *sql.DB
	settings     ServerSettings
	peers        map[string]*Peer
	nodes        map[string]*VPNNode
	orders       map[string]*PaymentOrder
	promos       map[string]*PromoCode
	broadcasts   map[string]*BroadcastTask
	byShortID    map[[8]byte]*Peer
	byIP         map[[4]byte]*Peer
	bySubToken   map[string]*Peer
	byTelegramID map[int64]*Peer
	dirty        bool
}

// Open loads existing state from SQLite WAL (.db/.sqlite) or JSON, or initializes fresh server credentials.
func Open(filePath string, defaultUDPAddr string, defaultAdminPassword string) (*Store, error) {
	if err := os.MkdirAll(filepath.Dir(filePath), 0o755); err != nil {
		return nil, fmt.Errorf("mkdir store dir: %w", err)
	}

	s := &Store{
		filePath:     filePath,
		peers:        make(map[string]*Peer),
		nodes:        make(map[string]*VPNNode),
		orders:       make(map[string]*PaymentOrder),
		promos:       make(map[string]*PromoCode),
		broadcasts:   make(map[string]*BroadcastTask),
		byShortID:    make(map[[8]byte]*Peer),
		byIP:         make(map[[4]byte]*Peer),
		bySubToken:   make(map[string]*Peer),
		byTelegramID: make(map[int64]*Peer),
	}

	if isSQLitePath(filePath) {
		db, err := openSQLiteDB(filePath)
		if err != nil {
			return nil, err
		}
		s.db = db
		loaded, err := s.loadFromSQLiteLocked()
		if err != nil {
			_ = db.Close()
			return nil, err
		}
		if loaded {
			migrated := s.ensurePeerTokensAndLocalNodeLocked()
			s.rebuildIndexesLocked()
			if migrated {
				_ = s.saveLocked()
			}
			return s, nil
		}
	} else if raw, err := os.ReadFile(filePath); err == nil && len(raw) > 0 {
		var ps persistedState
		if err := json.Unmarshal(raw, &ps); err != nil {
			return nil, fmt.Errorf("corrupt state file %s: %w", filePath, err)
		}
		s.settings = ps.Settings
		if s.settings.CountryCode == "" {
			s.settings.CountryCode = "SE"
		}
		if s.settings.Region == "" {
			s.settings.Region = "Stockholm, SE"
		}
		if ps.Peers != nil {
			s.peers = ps.Peers
		}
		if ps.Nodes != nil {
			s.nodes = ps.Nodes
		}
		if ps.Orders != nil {
			s.orders = ps.Orders
		}
		if ps.Promos != nil {
			s.promos = ps.Promos
		}
		if ps.Broadcasts != nil {
			s.broadcasts = ps.Broadcasts
		}
		migrated := s.ensurePeerTokensAndLocalNodeLocked()
		s.rebuildIndexesLocked()
		if migrated {
			_ = s.saveLocked()
		}
		return s, nil
	}

	kp, err := crypto.GenerateKeyPair()
	if err != nil {
		return nil, err
	}
	whSecret, _ := crypto.GenerateTokenBase64(18)
	if defaultUDPAddr == "" {
		defaultUDPAddr = "0.0.0.0:51820"
	}
	if defaultAdminPassword == "" {
		defaultAdminPassword = "admin"
	}
	adminHash, err := HashAdminPassword(defaultAdminPassword)
	if err != nil {
		return nil, err
	}

	s.settings = ServerSettings{
		ServerName:        "Sweden #1 (Primary)",
		CountryCode:       "SE",
		Region:            "Stockholm, Sweden",
		PublicEndpoint:    "127.0.0.1:51820",
		PublicTLSEndpoint: "127.0.0.1:8443",
		ListenUDP:         defaultUDPAddr,
		ListenTLS:         "0.0.0.0:8443",
		SubnetCIDR:        "10.8.0.1/24",
		DNSServers:        []string{"1.1.1.1", "8.8.8.8"},
		MTU:               1380,
		PrivateKeyHex:     kp.PrivateHex(),
		PublicKeyHex:      kp.PublicHex(),
		AdminPassHashHex:  adminHash,
		WebhookSecret:     "whsec_" + whSecret,
		BillingPricing:    DefaultBillingPricing(),
		Obfuscation:       true,
	}

	s.ensurePeerTokensAndLocalNodeLocked()
	s.rebuildIndexesLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return s, nil
}

// Close closes the underlying SQLite database handle if open.
func (s *Store) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.dirty {
		_ = s.saveLocked()
	}
	if s.db != nil {
		err := s.db.Close()
		s.db = nil
		return err
	}
	return nil
}

// StorageEngine returns "sqlite-wal" or "json" for diagnostics.
func (s *Store) StorageEngine() string {
	if s.db != nil {
		return "sqlite-wal"
	}
	return "json"
}

func (s *Store) ensurePeerTokensAndLocalNodeLocked() bool {
	changed := false
	if s.settings.PublicTLSEndpoint == "" {
		s.settings.PublicTLSEndpoint = "127.0.0.1:8443"
		changed = true
	}
	if s.settings.ListenTLS == "" {
		s.settings.ListenTLS = "0.0.0.0:8443"
		changed = true
	}
	if s.settings.WebhookSecret == "" {
		if sec, err := crypto.GenerateTokenBase64(18); err == nil {
			s.settings.WebhookSecret = "whsec_" + sec
			changed = true
		}
	}
	if s.settings.WSTunnelPath == "" {
		if sec, err := crypto.GenerateTokenBase64(18); err == nil {
			s.settings.WSTunnelPath = "/ws/" + sec
			changed = true
		}
	}
	if s.settings.BillingPricing.Validate() != nil {
		s.settings.BillingPricing = DefaultBillingPricing()
		changed = true
	}
	for _, p := range s.peers {
		if p.SubscriptionToken == "" {
			if tok, err := crypto.GenerateTokenBase64(12); err == nil {
				p.SubscriptionToken = "sub_" + tok
				changed = true
			}
		}
	}

	// Ensure primary local node entry always mirrors ServerSettings
	local, ok := s.nodes["node_local"]
	if !ok {
		local = &VPNNode{
			ID:              "node_local",
			Name:            s.settings.ServerName,
			Region:          s.settings.Region,
			CountryCode:     s.settings.CountryCode,
			Endpoint:        s.settings.PublicEndpoint,
			TLSEndpoint:     s.settings.PublicTLSEndpoint,
			PublicKeyHex:    s.settings.PublicKeyHex,
			IsLocal:         true,
			Status:          "online",
			LoadPercent:     12,
			LatencyMs:       18,
			LastHeartbeatAt: time.Now().UTC(),
			CreatedAt:       time.Now().UTC(),
		}
		s.nodes["node_local"] = local
		changed = true
	} else {
		local.Name = s.settings.ServerName
		local.Endpoint = s.settings.PublicEndpoint
		local.TLSEndpoint = s.settings.PublicTLSEndpoint
		local.PublicKeyHex = s.settings.PublicKeyHex
		if s.settings.CountryCode != "" {
			local.CountryCode = s.settings.CountryCode
		}
		if s.settings.Region != "" {
			local.Region = s.settings.Region
		}
		local.Status = "online"
		local.LastHeartbeatAt = time.Now().UTC()
	}

	return changed
}

// HashPassword computes the legacy unsalted SHA-256 hex digest with domain separation. It is kept
// only to recognise (and then upgrade) hashes written by older versions; new passwords are
// stored with HashAdminPassword.
func HashPassword(password string) string {
	sum := sha256.Sum256([]byte("AstraVPN-Admin-v1:" + password))
	return hex.EncodeToString(sum[:])
}

func (s *Store) rebuildIndexesLocked() {
	s.byShortID = make(map[[8]byte]*Peer, len(s.peers))
	s.byIP = make(map[[4]byte]*Peer, len(s.peers))
	s.bySubToken = make(map[string]*Peer, len(s.peers))
	s.byTelegramID = make(map[int64]*Peer)
	for _, p := range s.peers {
		if sid, err := p.ShortIDBytes(); err == nil {
			s.byShortID[sid] = p
		}
		if addr, err := netip.ParseAddr(p.AssignedIP); err == nil && addr.Is4() {
			s.byIP[addr.As4()] = p
		}
		if p.SubscriptionToken != "" {
			s.bySubToken[p.SubscriptionToken] = p
		}
		if p.TelegramUserID != 0 {
			s.byTelegramID[p.TelegramUserID] = p
		}
	}
}

func (s *Store) saveLocked() error {
	if s.db != nil {
		return s.saveToSQLiteLocked()
	}
	ps := persistedState{
		Settings:   s.settings,
		Peers:      s.peers,
		Nodes:      s.nodes,
		Orders:     s.orders,
		Promos:     s.promos,
		Broadcasts: s.broadcasts,
	}
	data, err := json.MarshalIndent(ps, "", "  ")
	if err != nil {
		return err
	}
	tmpPath := s.filePath + ".tmp"
	if err := os.WriteFile(tmpPath, data, 0o600); err != nil {
		return err
	}
	s.dirty = false
	return os.Rename(tmpPath, s.filePath)
}

// FlushTraffic persists in-memory traffic counters if any changed since last save.
func (s *Store) FlushTraffic() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.dirty {
		return nil
	}
	return s.saveLocked()
}

// GetSettings returns a copy of current server settings.
func (s *Store) GetSettings() ServerSettings {
	s.mu.RLock()
	defer s.mu.RUnlock()
	cp := s.settings
	cp.DNSServers = append([]string(nil), s.settings.DNSServers...)
	cp.BankTransfer = s.settings.BankTransfer.Clone()
	return cp
}

// UpdateSettings updates configurable server metadata and syncs the local primary node card.
func (s *Store) UpdateSettings(serverName, publicEndpoint string, dns []string, mtu int, obfuscation bool, newAdminPassword string, publicTLSEndpoint ...string) (ServerSettings, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if strings.TrimSpace(serverName) != "" {
		s.settings.ServerName = strings.TrimSpace(serverName)
	}
	if strings.TrimSpace(publicEndpoint) != "" {
		s.settings.PublicEndpoint = strings.TrimSpace(publicEndpoint)
	}
	// An explicit empty value means "the demo bridge is gone" — handled below so the direct
	// endpoint can be restored instead of the ws:// value sticking forever.
	if len(publicTLSEndpoint) > 0 {
		newTLS := strings.TrimSpace(publicTLSEndpoint[0])
		oldTLS := strings.TrimSpace(s.settings.PublicTLSEndpoint)
		// A ws:// / wss:// value switches the demo stand into WebSocket mode, but it must not
		// erase a real TCP/TLS fallback: losing "host:8443" silently disables the whole TLS rung
		// for every client. Remember the direct endpoint and restore it when the demo value goes.
		if strings.HasPrefix(newTLS, "ws://") || strings.HasPrefix(newTLS, "wss://") {
			if oldTLS != "" && !strings.HasPrefix(oldTLS, "ws://") && !strings.HasPrefix(oldTLS, "wss://") {
				s.settings.DirectTLSEndpoint = oldTLS
			}
			s.settings.PublicTLSEndpoint = newTLS
		} else if s.settings.DirectTLSEndpoint != "" {
			s.settings.PublicTLSEndpoint = s.settings.DirectTLSEndpoint
			s.settings.DirectTLSEndpoint = ""
		} else {
			s.settings.PublicTLSEndpoint = newTLS
		}
	}
	if len(dns) > 0 {
		s.settings.DNSServers = dns
	}
	if mtu >= 1200 && mtu <= 1500 {
		s.settings.MTU = mtu
	}
	s.settings.Obfuscation = obfuscation
	if strings.TrimSpace(newAdminPassword) != "" {
		hashed, err := HashAdminPassword(newAdminPassword)
		if err != nil {
			return s.settings, err
		}
		s.settings.AdminPassHashHex = hashed
	}
	s.ensurePeerTokensAndLocalNodeLocked()
	if err := s.saveLocked(); err != nil {
		return s.settings, err
	}
	return s.settings, nil
}

// UpdateClientLinks updates commercial customer links (Telegram Renewal Bot, Support Chat, Privacy Policy/Offer).
func (s *Store) UpdateClientLinks(botRenewURL, supportURL, privacyURL *string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if botRenewURL != nil {
		s.settings.BotRenewURL = strings.TrimSpace(*botRenewURL)
	}
	if supportURL != nil {
		s.settings.SupportURL = strings.TrimSpace(*supportURL)
	}
	if privacyURL != nil {
		s.settings.PrivacyURL = strings.TrimSpace(*privacyURL)
	}
	return s.saveLocked()
}

// --- Multi-Server VPN Node Management (Control Plane <-> Data Plane) ---

// RegisterNodeRequest defines parameters to add a new remote VPS location to the cluster.
type RegisterNodeRequest struct {
	Name         string `json:"name"`
	Region       string `json:"region"`
	CountryCode  string `json:"country_code"`
	Endpoint     string `json:"endpoint"`
	PublicKeyHex string `json:"public_key_hex"` // Optional: if empty, generates a keypair or awaits agent registration
}

// CreateNode registers an additional VPN server node for scaling across regions/countries.
func (s *Store) CreateNode(req RegisterNodeRequest) (*VPNNode, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	name := strings.TrimSpace(req.Name)
	endpoint := strings.TrimSpace(req.Endpoint)
	if name == "" || endpoint == "" {
		return nil, "", errors.New("node name and endpoint (host:port) are required")
	}

	cc := strings.ToUpper(strings.TrimSpace(req.CountryCode))
	if len(cc) != 2 {
		cc = "NL"
	}
	region := strings.TrimSpace(req.Region)
	if region == "" {
		region = name
	}

	pubHex := strings.TrimSpace(req.PublicKeyHex)
	generatedPrivHex := ""
	if pubHex == "" {
		kp, err := crypto.GenerateKeyPair()
		if err != nil {
			return nil, "", err
		}
		pubHex = kp.PublicHex()
		generatedPrivHex = kp.PrivateHex()
	} else {
		if _, err := crypto.ParsePublicKeyHex(pubHex); err != nil {
			return nil, "", fmt.Errorf("invalid public_key_hex: %w", err)
		}
	}

	idTok, err := crypto.GenerateTokenBase64(6)
	if err != nil {
		return nil, "", err
	}
	agentTok, err := crypto.GenerateTokenBase64(18)
	if err != nil {
		return nil, "", err
	}

	node := &VPNNode{
		ID:              "node_" + idTok,
		Name:            name,
		Region:          region,
		CountryCode:     cc,
		Endpoint:        endpoint,
		PublicKeyHex:    pubHex,
		AgentToken:      "agt_" + agentTok,
		IsLocal:         false,
		Status:          "standby",
		LoadPercent:     5,
		LatencyMs:       34,
		LastHeartbeatAt: time.Now().UTC(),
		CreatedAt:       time.Now().UTC(),
	}

	s.nodes[node.ID] = node
	if err := s.saveLocked(); err != nil {
		return nil, "", err
	}
	cp := *node
	return &cp, generatedPrivHex, nil
}

// ListNodes returns all VPN nodes (local primary node first, then sorted by creation date).
func (s *Store) ListNodes() []*VPNNode {
	s.mu.RLock()
	defer s.mu.RUnlock()

	out := make([]*VPNNode, 0, len(s.nodes))
	for _, n := range s.nodes {
		cp := *n
		if !cp.IsLocal && time.Since(cp.LastHeartbeatAt) > 90*time.Second && cp.Status == "online" {
			cp.Status = "standby"
		}
		out = append(out, &cp)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].IsLocal != out[j].IsLocal {
			return out[i].IsLocal
		}
		return out[i].CreatedAt.Before(out[j].CreatedAt)
	})
	return out
}

// DeleteNode removes a secondary VPN node (the embedded primary node cannot be deleted).
func (s *Store) DeleteNode(nodeID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	n, ok := s.nodes[nodeID]
	if !ok {
		return ErrNodeNotFound
	}
	if n.IsLocal {
		return errors.New("cannot delete primary embedded node")
	}
	delete(s.nodes, nodeID)
	return s.saveLocked()
}

// AuthenticateNodeAgent verifies a remote `cmd/vpn-node` bearer token and updates node telemetry/pubkey.
func (s *Store) AuthenticateNodeAgent(agentToken string, publicKeyHex string, endpoint string, activeSessions int) (*VPNNode, []NodeSyncPeer, ServerSettings, error) {
	return s.AuthenticateNodeAgentWithTrafficDeltas(agentToken, publicKeyHex, endpoint, activeSessions, nil)
}

// AuthenticateNodeAgentWithTrafficDeltas authenticates and applies a node's traffic report under
// one store lock. In particular, no unauthenticated sync request can alter quota counters.
func (s *Store) AuthenticateNodeAgentWithTrafficDeltas(agentToken string, publicKeyHex string, endpoint string, activeSessions int, trafficDeltas map[string][2]uint64) (*VPNNode, []NodeSyncPeer, ServerSettings, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	var matched *VPNNode
	for _, n := range s.nodes {
		if !n.IsLocal && n.AgentToken != "" && n.AgentToken == agentToken {
			matched = n
			break
		}
	}
	if matched == nil {
		return nil, nil, ServerSettings{}, errors.New("invalid node agent token")
	}

	for peerID, delta := range trafficDeltas {
		if delta[0] == 0 && delta[1] == 0 {
			continue
		}
		if peer, ok := s.peers[peerID]; ok {
			if s.rollTrafficPeriodLocked(peer) {
				s.dirty = true
			}
			peer.BytesRx += delta[0]
			peer.BytesTx += delta[1]
			s.dirty = true
		}
	}

	if publicKeyHex != "" {
		if _, err := crypto.ParsePublicKeyHex(publicKeyHex); err == nil {
			matched.PublicKeyHex = publicKeyHex
		}
	}
	if endpoint != "" {
		matched.Endpoint = endpoint
	}
	matched.Status = "online"
	matched.ActiveSessions = activeSessions
	matched.LoadPercent = minInt(100, 8+activeSessions*5)
	matched.LastHeartbeatAt = time.Now().UTC()
	s.dirty = true

	peersOut := make([]NodeSyncPeer, 0, len(s.peers))
	for _, p := range s.peers {
		peersOut = append(peersOut, NodeSyncPeer{
			ID:              p.ID,
			ShortIDHex:      p.ShortIDHex,
			Name:            p.Name,
			AssignedIP:      p.AssignedIP,
			PublicKeyHex:    p.PublicKeyHex,
			PresharedKeyHex: p.PresharedKeyHex,
			Enabled:         p.Enabled && !p.ManuallyBlocked,
			TrafficLimitGB:  p.TrafficLimitGB,
			ExpiresAt:       p.ExpiresAt,
			BytesRx:         p.BytesRx,
			BytesTx:         p.BytesTx,
			MorphingEnabled: p.MorphingEnabled,
		})
	}

	cpNode := *matched
	return &cpNode, peersOut, s.settings, nil
}

// SyncFromPeersSnapshot replaces local peer records on a remote `vpn-node` agent with the Control Plane snapshot.
func (s *Store) SyncFromPeersSnapshot(peersSnap []NodeSyncPeer, subnetCIDR string, mtu int) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if subnetCIDR != "" {
		s.settings.SubnetCIDR = subnetCIDR
	}
	if mtu >= 1200 {
		s.settings.MTU = mtu
	}

	updated := make(map[string]*Peer, len(peersSnap))
	for _, sp := range peersSnap {
		existing := s.peers[sp.ID]
		p := &Peer{
			ID:              sp.ID,
			ShortIDHex:      sp.ShortIDHex,
			Name:            sp.Name,
			AssignedIP:      sp.AssignedIP,
			PublicKeyHex:    sp.PublicKeyHex,
			PresharedKeyHex: sp.PresharedKeyHex,
			Enabled:         sp.Enabled,
			TrafficLimitGB:  sp.TrafficLimitGB,
			ExpiresAt:       sp.ExpiresAt,
			BytesRx:         sp.BytesRx,
			BytesTx:         sp.BytesTx,
			MorphingEnabled: sp.MorphingEnabled,
		}
		if existing != nil {
			p.LastHandshakeAt = existing.LastHandshakeAt
			p.LastEndpoint = existing.LastEndpoint
		}
		updated[p.ID] = p
	}
	s.peers = updated
	s.rebuildIndexesLocked()
}

// UpdateLocalNodeRuntimeStats updates active session count on the primary embedded node.
func (s *Store) UpdateLocalNodeRuntimeStats(activeSessions int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if local, ok := s.nodes["node_local"]; ok {
		local.ActiveSessions = activeSessions
		local.LoadPercent = minInt(100, 10+activeSessions*6)
		local.LastHeartbeatAt = time.Now().UTC()
	}
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// --- Peer & Subscription Management ---

// CreatePeerRequest defines parameters for provisioning a new VPN peer.
type CreatePeerRequest struct {
	Name            string  `json:"name"`
	Email           string  `json:"email"`
	Note            string  `json:"note"`
	TrafficLimitGB  float64 `json:"traffic_limit_gb"`
	ExpiresInDays   int     `json:"expires_in_days"` // 0 = never expires
	MaxDevices      int     `json:"max_devices"`     // 0 defaults to 3
	MorphingEnabled *bool   `json:"morphing_enabled,omitempty"`
}

// CreatePeer allocates a unique VPN IP, Subscription Token, X25519 keypair, PSK, and ShortID.
func (s *Store) CreatePeer(req CreatePeerRequest) (*Peer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	name := strings.TrimSpace(req.Name)
	if name == "" {
		return nil, errors.New("peer name is required")
	}

	nextIP, err := s.allocateNextIPLocked()
	if err != nil {
		return nil, err
	}

	kp, err := crypto.GenerateKeyPair()
	if err != nil {
		return nil, err
	}
	psk, err := crypto.GeneratePSKHex()
	if err != nil {
		return nil, err
	}
	idToken, err := crypto.GenerateTokenBase64(9)
	if err != nil {
		return nil, err
	}
	subTok, err := crypto.GenerateTokenBase64(12)
	if err != nil {
		return nil, err
	}

	var shortIDBytes [8]byte
	for {
		rnd, err := crypto.GenerateRandomBytes(8)
		if err != nil {
			return nil, err
		}
		copy(shortIDBytes[:], rnd)
		if _, exists := s.byShortID[shortIDBytes]; !exists {
			break
		}
	}

	var expiresAt *time.Time
	if req.ExpiresInDays > 0 {
		t := time.Now().UTC().Add(time.Duration(req.ExpiresInDays) * 24 * time.Hour)
		expiresAt = &t
	}

	morph := s.settings.Obfuscation
	if req.MorphingEnabled != nil {
		morph = *req.MorphingEnabled
	}

	maxDevs := req.MaxDevices
	if maxDevs <= 0 {
		maxDevs = 3
	}

	peer := &Peer{
		ID:                "peer_" + idToken,
		SubscriptionToken: "sub_" + subTok,
		MaxDevices:        maxDevs,
		ShortIDHex:        hex.EncodeToString(shortIDBytes[:]),
		Name:              name,
		Email:             strings.TrimSpace(req.Email),
		Note:              strings.TrimSpace(req.Note),
		AssignedIP:        nextIP.String(),
		PrivateKeyHex:     kp.PrivateHex(),
		PublicKeyHex:      kp.PublicHex(),
		PresharedKeyHex:   psk,
		Enabled:           true,
		TrafficLimitGB:    req.TrafficLimitGB,
		ExpiresAt:         expiresAt,
		CreatedAt:         time.Now().UTC(),
		MorphingEnabled:   morph,
	}

	s.peers[peer.ID] = peer
	s.rebuildIndexesLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *peer
	return &cp, nil
}

func (s *Store) allocateNextIPLocked() (netip.Addr, error) {
	prefix, err := netip.ParsePrefix(s.settings.SubnetCIDR)
	if err != nil {
		return netip.Addr{}, fmt.Errorf("invalid server subnet_cidr %q: %w", s.settings.SubnetCIDR, err)
	}
	serverIP := prefix.Addr()
	netPrefix := prefix.Masked()

	cur := netPrefix.Addr().Next()
	for netPrefix.Contains(cur) {
		ip4 := cur.As4()
		if cur != serverIP && ip4[3] != 0 && ip4[3] != 255 {
			if _, used := s.byIP[ip4]; !used {
				return cur, nil
			}
		}
		cur = cur.Next()
	}
	return netip.Addr{}, ErrSubnetExhausted
}

// ListPeers returns all peers sorted by creation date (newest first).
func (s *Store) ListPeers() []*Peer {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*Peer, 0, len(s.peers))
	for _, p := range s.peers {
		cp := *p
		out = append(out, &cp)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return out
}

// GetPeer returns a peer copy by ID.
func (s *Store) GetPeer(id string) (*Peer, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.peers[id]
	if !ok {
		return nil, ErrPeerNotFound
	}
	cp := *p
	return &cp, nil
}

// LookupBySubscriptionToken finds a peer by their mobile/client SubscriptionToken.
func (s *Store) LookupBySubscriptionToken(subToken string) (*Peer, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.bySubToken[strings.TrimSpace(subToken)]
	if !ok {
		return nil, ErrInvalidSubToken
	}
	cp := *p
	return &cp, nil
}

// LookupByShortID finds a peer by its 8-byte wire ShortID.
func (s *Store) LookupByShortID(shortID [8]byte) (*Peer, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.byShortID[shortID]
	if !ok {
		return nil, false
	}
	cp := *p
	return &cp, true
}

// LookupByIPv4 finds a peer by its assigned virtual IPv4 address.
func (s *Store) LookupByIPv4(ip [4]byte) (*Peer, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.byIP[ip]
	if !ok {
		return nil, false
	}
	cp := *p
	return &cp, true
}

// UpdatePeerRequest modifies peer attributes.
type UpdatePeerRequest struct {
	Name            *string  `json:"name,omitempty"`
	Email           *string  `json:"email,omitempty"`
	Note            *string  `json:"note,omitempty"`
	Enabled         *bool    `json:"enabled,omitempty"`
	TrafficLimitGB  *float64 `json:"traffic_limit_gb,omitempty"`
	MaxDevices      *int     `json:"max_devices,omitempty"`
	ResetTraffic    bool     `json:"reset_traffic,omitempty"`
	MorphingEnabled *bool    `json:"morphing_enabled,omitempty"`
	ExpiresInDays   *int     `json:"expires_in_days,omitempty"` // Sets expiry relative to now (<=0 makes unlimited)
	ExtendDays      *int     `json:"extend_days,omitempty"`     // Stacks +N days onto existing active expiry (or from now if expired)
}

// UpdatePeer updates a peer and saves changes to disk.
func (s *Store) UpdatePeer(id string, req UpdatePeerRequest) (*Peer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	p, ok := s.peers[id]
	if !ok {
		return nil, ErrPeerNotFound
	}
	if req.Name != nil && strings.TrimSpace(*req.Name) != "" {
		p.Name = strings.TrimSpace(*req.Name)
	}
	if req.Email != nil {
		p.Email = strings.TrimSpace(*req.Email)
	}
	if req.Note != nil {
		p.Note = strings.TrimSpace(*req.Note)
	}
	if req.Enabled != nil {
		p.Enabled = *req.Enabled
		p.ManuallyBlocked = !*req.Enabled
	}
	if req.TrafficLimitGB != nil && *req.TrafficLimitGB >= 0 {
		p.TrafficLimitGB = *req.TrafficLimitGB
	}
	if req.MaxDevices != nil && *req.MaxDevices >= 1 && *req.MaxDevices <= 50 {
		p.MaxDevices = *req.MaxDevices
	}
	if req.ResetTraffic {
		p.BytesRx = 0
		p.BytesTx = 0
	}
	if req.MorphingEnabled != nil {
		p.MorphingEnabled = *req.MorphingEnabled
	}
	if req.ExpiresInDays != nil {
		if *req.ExpiresInDays <= 0 {
			p.ExpiresAt = nil
		} else {
			t := time.Now().UTC().Add(time.Duration(*req.ExpiresInDays) * 24 * time.Hour)
			p.ExpiresAt = &t
		}
	}
	if req.ExtendDays != nil && *req.ExtendDays > 0 {
		now := time.Now().UTC()
		base := now
		if p.ExpiresAt != nil && p.ExpiresAt.After(now) {
			base = *p.ExpiresAt
		}
		t := base.Add(time.Duration(*req.ExtendDays) * 24 * time.Hour)
		p.ExpiresAt = &t
		p.Enabled = !p.ManuallyBlocked
	}

	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *p
	return &cp, nil
}

// RotatePeerKeys regenerates X25519 keys, PSK, and SubscriptionToken for an existing peer.
func (s *Store) RotatePeerKeys(id string) (*Peer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	p, ok := s.peers[id]
	if !ok {
		return nil, ErrPeerNotFound
	}
	kp, err := crypto.GenerateKeyPair()
	if err != nil {
		return nil, err
	}
	psk, err := crypto.GeneratePSKHex()
	if err != nil {
		return nil, err
	}
	subTok, err := crypto.GenerateTokenBase64(12)
	if err != nil {
		return nil, err
	}
	p.PrivateKeyHex = kp.PrivateHex()
	p.PublicKeyHex = kp.PublicHex()
	p.PresharedKeyHex = psk
	p.SubscriptionToken = "sub_" + subTok

	s.rebuildIndexesLocked()
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *p
	return &cp, nil
}

// DeletePeer removes a peer and frees its virtual IP.
func (s *Store) DeletePeer(id string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.peers[id]; !ok {
		return ErrPeerNotFound
	}
	delete(s.peers, id)
	s.rebuildIndexesLocked()
	return s.saveLocked()
}

// RecordHandshake updates last handshake timestamp and remote UDP endpoint.
func (s *Store) RecordHandshake(peerID string, endpoint string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if p, ok := s.peers[peerID]; ok {
		now := time.Now().UTC()
		p.LastHandshakeAt = &now
		p.LastEndpoint = endpoint
		s.dirty = true
	}
}

// AddTraffic increments peer RX/TX counters and returns whether the peer is still within quota.
func (s *Store) AddTraffic(peerID string, rxDelta, txDelta uint64) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.peers[peerID]
	if !ok {
		return false
	}
	if s.rollTrafficPeriodLocked(p) {
		s.dirty = true
	}
	p.BytesRx += rxDelta
	p.BytesTx += txDelta
	s.dirty = true
	allowed, _ := p.IsAllowed()
	return allowed
}

// trafficPeriodLength is the quota window for metered plans. Pro/Max are unlimited, but the
// window still applies to Trial peers so "осталось ГБ в этом месяце" is well defined.
const trafficPeriodLength = 30 * 24 * time.Hour

// rollTrafficPeriodLocked starts a fresh monthly traffic window when the previous one elapsed.
// Returns true when counters were reset. Caller must hold s.mu for writing.
func (s *Store) rollTrafficPeriodLocked(p *Peer) bool {
	now := time.Now().UTC()
	start := now
	if p.TrafficPeriodStart != nil && !p.TrafficPeriodStart.IsZero() {
		start = *p.TrafficPeriodStart
	}
	if now.Sub(start) < trafficPeriodLength {
		if p.TrafficPeriodStart == nil {
			p.TrafficPeriodStart = &start
			return true
		}
		return false
	}
	// Whole periods may have been skipped (server offline) — advance to the current window.
	for now.Sub(start) >= trafficPeriodLength {
		start = start.Add(trafficPeriodLength)
	}
	p.TrafficPeriodStart = &start
	p.BytesRx = 0
	p.BytesTx = 0
	return true
}

// RollTrafficPeriods sweeps every peer, resetting quotas whose monthly window has expired.
// The server calls it from a background ticker so an idle account still resets on schedule.
func (s *Store) RollTrafficPeriods() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	reset := 0
	for _, p := range s.peers {
		if s.rollTrafficPeriodLocked(p) {
			reset++
		}
	}
	if reset > 0 {
		s.dirty = true
	}
	return reset
}

// ExportClientProfile builds the ready-to-import ClientProfileConfig for a peer on the primary node.
func (s *Store) ExportClientProfile(peerID string) (*ClientProfileConfig, error) {
	return s.ExportClientProfileForNode(peerID, "node_local")
}

// ExportClientProfileForNode builds a ClientProfileConfig targeting a specific VPNNode in the cluster.
func (s *Store) ExportClientProfileForNode(peerID string, nodeID string) (*ClientProfileConfig, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()

	p, ok := s.peers[peerID]
	if !ok {
		return nil, ErrPeerNotFound
	}
	node, ok := s.nodes[nodeID]
	if !ok {
		node = s.nodes["node_local"]
	}

	prefix, err := netip.ParsePrefix(s.settings.SubnetCIDR)
	prefixBits := 24
	if err == nil {
		prefixBits = prefix.Bits()
	}

	ep := s.settings.PublicEndpoint
	tlsEP := s.settings.PublicTLSEndpoint
	pubKey := s.settings.PublicKeyHex
	nID := "node_local"
	nName := s.settings.ServerName
	cc := s.settings.CountryCode
	if node != nil {
		ep = node.Endpoint
		tlsEP = node.TLSEndpoint
		pubKey = node.PublicKeyHex
		nID = node.ID
		nName = node.Name
		cc = node.CountryCode
	}

	return &ClientProfileConfig{
		Version:         1,
		ProfileName:     p.Name,
		NodeID:          nID,
		NodeName:        nName,
		CountryCode:     cc,
		ServerEndpoint:  ep,
		TLSEndpoint:     tlsEP,
		ServerPublicKey: pubKey,
		PeerShortID:     p.ShortIDHex,
		ClientPrivKey:   p.PrivateKeyHex,
		PresharedKey:    p.PresharedKeyHex,
		AssignedIP:      p.AssignedIP,
		SubnetPrefix:    prefixBits,
		DNS:             append([]string(nil), s.settings.DNSServers...),
		MTU:             s.settings.MTU,
		Morphing:        p.MorphingEnabled,
	}, nil
}

const (
	// CurrentAndroidVersionCode is what the Control Plane advertises to the commercial app.
	//
	// THIS MUST BE BUMPED WITH build.gradle.kts. The commercial build never asks GitHub for
	// updates (that dependency is deliberately absent from the product) — it only asks the
	// Control Plane. A server still advertising 21 while the APK is 26 tells every customer's
	// phone there is nothing to install, so bug fixes never reach them.
	CurrentAndroidVersionCode = 66
	CurrentAndroidVersionName = "2.10.30"
	// Self-hosted fallback: served by the Control Plane itself from ./downloads
	DefaultApkDownloadURL = "/download/AstraVPN.apk"

	CurrentAdminVersionCode = 12
	CurrentAdminVersionName = "2.5.0"
	DefaultAdminApkURL      = "/download/AstraVPN-Admin.apk"
)

// AbsoluteAppURL turns a possibly-relative APK path into an absolute URL bound to the exact
// Control Plane host the client reached (works both for the owner's VPS and the demo mirrors).
func AbsoluteAppURL(rawURL, requestHost string, https bool) string {
	u := strings.TrimSpace(rawURL)
	if u == "" {
		return ""
	}
	if strings.HasPrefix(u, "http://") || strings.HasPrefix(u, "https://") {
		return u
	}
	if requestHost == "" {
		return u
	}
	scheme := "http"
	if https {
		scheme = "https"
	}
	return scheme + "://" + requestHost + "/" + strings.TrimPrefix(u, "/")
}

func appUpdateInfo(versionCode int, versionName, apkURL, notes, requestHost string, https bool) AppUpdateInfo {
	return AppUpdateInfo{
		LatestVersionCode: versionCode,
		LatestVersionName: versionName,
		ApkDownloadURL:    AbsoluteAppURL(apkURL, requestHost, https),
		ReleaseNotes:      notes,
	}
}

// RegisterOrVerifyDevice enforces the per-subscription device limit (default 3 smartphones/devices).
// If deviceID is empty (legacy CLI/tests), it succeeds without consuming a device slot.
func (s *Store) RegisterOrVerifyDevice(subToken, deviceID, deviceName, platform, appVersion string) error {
	devID := strings.TrimSpace(deviceID)
	if devID == "" {
		return nil
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	p, ok := s.bySubToken[strings.TrimSpace(subToken)]
	if !ok {
		return ErrInvalidSubToken
	}
	if p.MaxDevices <= 0 {
		p.MaxDevices = 3
	}

	now := time.Now().UTC()
	for i := range p.Devices {
		if p.Devices[i].DeviceID == devID {
			if strings.TrimSpace(deviceName) != "" {
				p.Devices[i].DeviceName = strings.TrimSpace(deviceName)
			}
			if strings.TrimSpace(appVersion) != "" {
				p.Devices[i].AppVersion = strings.TrimSpace(appVersion)
			}
			p.Devices[i].LastSeen = now
			_ = s.saveLocked()
			return nil
		}
	}

	if len(p.Devices) >= p.MaxDevices {
		return fmt.Errorf("%w: привязано %d из %d", ErrDeviceLimitReached, len(p.Devices), p.MaxDevices)
	}

	label := strings.TrimSpace(deviceName)
	if label == "" {
		label = "Android Device"
	}
	plat := strings.TrimSpace(platform)
	if plat == "" {
		plat = "android"
	}
	p.Devices = append(p.Devices, PeerDevice{
		DeviceID:   devID,
		DeviceName: label,
		Platform:   plat,
		AppVersion: strings.TrimSpace(appVersion),
		FirstSeen:  now,
		LastSeen:   now,
	})
	return s.saveLocked()
}

// ResetPeerDevices unbinds all or a single device from a subscription (called from Android Profile, Telegram Bot, or Admin Panel).
func (s *Store) ResetPeerDevices(subTokenOrPeerID string, specificDeviceID string) (*Peer, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	tok := strings.TrimSpace(subTokenOrPeerID)
	p, ok := s.bySubToken[tok]
	if !ok {
		p, ok = s.peers[tok]
	}
	if !ok {
		return nil, ErrPeerNotFound
	}

	if strings.TrimSpace(specificDeviceID) == "" {
		p.Devices = nil
	} else {
		filtered := make([]PeerDevice, 0, len(p.Devices))
		for _, d := range p.Devices {
			if d.DeviceID != strings.TrimSpace(specificDeviceID) {
				filtered = append(filtered, d)
			}
		}
		p.Devices = filtered
	}
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	cp := *p
	cp.Devices = append([]PeerDevice(nil), p.Devices...)
	return &cp, nil
}

// BuildClientManifest constructs the full multi-server manifest returned to the Android/iOS/Desktop client app.
func (s *Store) BuildClientManifest(subToken string) (*ClientSubscriptionManifest, error) {
	return s.BuildClientManifestForRequestHost(subToken, "", false)
}

// BuildClientManifestForRequestHost constructs the client manifest and, when the embedded local node
// uses a WebSocket tunnel (`ws://` or `wss://`) and requestHost is present, dynamically binds the WSS/WS
// tunnel host to the exact domain the client just reached so mirror domains (lhr.life / pinggy.link / trycloudflare)
// never mismatch!
func (s *Store) BuildClientManifestForRequestHost(subToken string, requestHost string, requestHTTPS bool) (*ClientSubscriptionManifest, error) {
	nodes := s.ListNodes()

	s.mu.RLock()
	p, ok := s.bySubToken[strings.TrimSpace(subToken)]
	if !ok {
		s.mu.RUnlock()
		return nil, ErrInvalidSubToken
	}
	peerCopy := *p
	prefix, err := netip.ParsePrefix(s.settings.SubnetCIDR)
	prefixBits := 24
	if err == nil {
		prefixBits = prefix.Bits()
	}
	dnsCopy := append([]string(nil), s.settings.DNSServers...)
	mtu := s.settings.MTU
	botRenewURL := s.settings.BotRenewURL
	supportURL := s.settings.SupportURL
	privacyURL := s.settings.PrivacyURL
	s.mu.RUnlock()

	allowed, reason := peerCopy.IsAllowed()
	var limitBytes uint64
	if peerCopy.TrafficLimitGB > 0 {
		limitBytes = uint64(peerCopy.TrafficLimitGB * 1024 * 1024 * 1024)
	}
	// When the current quota window ends — the client renders "сброс 12 января".
	var trafficResetAt *time.Time
	periodStart := peerCopy.TrafficPeriodStart
	if periodStart == nil || periodStart.IsZero() {
		now := time.Now().UTC()
		if periodStart == nil {
			resetAt := now.Add(trafficPeriodLength)
			trafficResetAt = &resetAt
		}
	} else {
		resetAt := periodStart.Add(trafficPeriodLength)
		trafficResetAt = &resetAt
	}

	nodeOptions := make([]ClientNodeOption, 0, len(nodes))
	recommendedID := ""
	bestScore := 999999

	for _, n := range nodes {
		tlsEP := n.TLSEndpoint
		if n.IsLocal && requestHost != "" && (strings.HasPrefix(tlsEP, "wss://") || strings.HasPrefix(tlsEP, "ws://") || strings.HasSuffix(n.Endpoint, ":9")) {
			wsScheme := "ws"
			if requestHTTPS || strings.HasPrefix(tlsEP, "wss://") {
				wsScheme = "wss"
			}
			// The secret path, never the public one: a profile naming /api/tunnel/ws gives DPI
			// the exact URL to fingerprint. Only fall back when no secret exists yet.
			secretPath := strings.TrimSpace(s.settings.WSTunnelPath)
			if secretPath == "" {
				secretPath = "/api/tunnel/ws"
			}
			if !strings.HasPrefix(secretPath, "/") {
				secretPath = "/" + secretPath
			}
			tlsEP = fmt.Sprintf("%s://%s%s", wsScheme, requestHost, secretPath)
		}

		cfg := ClientProfileConfig{
			Version:         1,
			ProfileName:     peerCopy.Name,
			NodeID:          n.ID,
			NodeName:        n.Name,
			CountryCode:     n.CountryCode,
			ServerEndpoint:  n.Endpoint,
			TLSEndpoint:     tlsEP,
			ServerPublicKey: n.PublicKeyHex,
			PeerShortID:     peerCopy.ShortIDHex,
			ClientPrivKey:   peerCopy.PrivateKeyHex,
			PresharedKey:    peerCopy.PresharedKeyHex,
			AssignedIP:      peerCopy.AssignedIP,
			SubnetPrefix:    prefixBits,
			DNS:             dnsCopy,
			MTU:             mtu,
			Morphing:        peerCopy.MorphingEnabled,
		}
		uri, _ := cfg.ToAstraURI()
		nodeOptions = append(nodeOptions, ClientNodeOption{
			ID:           n.ID,
			Name:         n.Name,
			Region:       n.Region,
			CountryCode:  n.CountryCode,
			Status:       n.Status,
			LoadPercent:  n.LoadPercent,
			LatencyMs:    n.LatencyMs,
			AstraURI:     uri,
			TunnelConfig: cfg,
		})

		score := n.LoadPercent*2 + n.LatencyMs
		if n.Status == "online" && score < bestScore {
			bestScore = score
			recommendedID = n.ID
		}
	}
	if recommendedID == "" && len(nodeOptions) > 0 {
		recommendedID = nodeOptions[0].ID
	}

	maxDevs := peerCopy.MaxDevices
	if maxDevs <= 0 {
		maxDevs = 3
	}
	devsCopy := append([]PeerDevice(nil), peerCopy.Devices...)

	return &ClientSubscriptionManifest{
		SubscriptionToken: peerCopy.SubscriptionToken,
		UserName:          peerCopy.Name,
		Allowed:           allowed,
		BlockReason:       reason,
		AssignedIP:        peerCopy.AssignedIP,
		TrafficUsedBytes:  peerCopy.BytesRx + peerCopy.BytesTx,
		TrafficLimitBytes: limitBytes,
		TrafficResetAt:    trafficResetAt,
		PlanID:            peerCopy.PlanID,
		PlanName:          peerCopy.PlanName,
		PlanIsTrial:       peerCopy.PlanIsTrial,
		ExpiresAt:         peerCopy.ExpiresAt,
		MaxDevices:        maxDevs,
		DevicesUsed:       len(devsCopy),
		Devices:           devsCopy,
		AppUpdate: appUpdateInfo(
			CurrentAndroidVersionCode,
			CurrentAndroidVersionName,
			DefaultApkDownloadURL,
			"Упрощённый вход по ключу из бота, пресет банков РФ в один тап, реальный пинг смартфона и напоминания о подписке",
			requestHost,
			requestHTTPS,
		),
		BotRenewURL:       botRenewURL,
		SupportURL:        supportURL,
		PrivacyURL:        privacyURL,
		RecommendedNodeID: recommendedID,
		Nodes:             nodeOptions,
		WSEndpoint:        s.stealthWSEndpointLocked(requestHost),
	}, nil
}

// stealthWSEndpointLocked builds the wss:// address of the hidden tunnel: real domain, TLS on
// 443, random path. Returns "" when the operator has not configured a WebSocket front door.
func (s *Store) stealthWSEndpointLocked(requestHost string) string {
	path := strings.TrimSpace(s.settings.WSTunnelPath)
	if path == "" {
		return ""
	}
	host := strings.TrimSpace(requestHost)
	if host == "" {
		host = strings.TrimSpace(s.settings.PublicTLSEndpoint)
	}
	if host == "" {
		return ""
	}
	// Strip any port: the front door is always plain 443 behind Caddy/Cloudflare.
	if idx := strings.LastIndex(host, ":"); idx > 0 && !strings.Contains(host[idx:], "://") {
		if _, err := strconv.Atoi(strings.TrimPrefix(host[idx:], ":")); err == nil {
			host = host[:idx]
		}
	}
	if host == "" {
		return ""
	}
	if !strings.HasPrefix(path, "/") {
		path = "/" + path
	}
	return "wss://" + host + path
}
