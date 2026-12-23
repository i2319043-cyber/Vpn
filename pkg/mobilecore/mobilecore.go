// Package mobilecore provides a gomobile-compatible SDK bridge for Android (Kotlin/Java .aar)
// and future iOS (.xcframework) clients. All exported types and method signatures intentionally
// stick to Go primitives (int, int64, string, bool, interfaces) required by `gomobile bind`.
package mobilecore

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/engine"
	"github.com/i2319043-cyber/Vpn/internal/store"
	"github.com/i2319043-cyber/Vpn/internal/tun"
)

// SocketProtector is implemented on Android by Kotlin VpnService:
//
//	override fun protect(fd: Int): Boolean = vpnService.protect(fd)
//
// Protecting the outer UDP socket prevents routing loops when Android routes 0.0.0.0/0 into TUN.
type SocketProtector interface {
	Protect(fd int) bool
}

// StateListener receives lifecycle callbacks in the Android UI / ForegroundService.
type StateListener interface {
	OnStateChanged(state string, detail string)
}

// TunnelConfigPreview returns parsed profile parameters BEFORE VpnService.Builder.establish()
// is called on Android, so Kotlin knows which IP, prefix, DNS, and MTU to pass into VpnService.Builder.
type TunnelConfigPreview struct {
	ProfileName  string
	AssignedIP   string
	SubnetPrefix int
	DNSCSV       string
	MTU          int
	Endpoint     string
	TLSEndpoint  string
	Morphing     bool
}

// ParseProfileForBuilder parses either an `astra://...` URI or raw JSON config
// and returns the parameters needed by Android `VpnService.Builder`.
func ParseProfileForBuilder(uriOrJSON string) (*TunnelConfigPreview, error) {
	cfg, err := parseFlexibleConfig(uriOrJSON)
	if err != nil {
		return nil, err
	}
	return &TunnelConfigPreview{
		ProfileName:  cfg.ProfileName,
		AssignedIP:   cfg.AssignedIP,
		SubnetPrefix: cfg.SubnetPrefix,
		DNSCSV:       strings.Join(cfg.DNS, ","),
		MTU:          cfg.MTU,
		Endpoint:     cfg.ServerEndpoint,
		TLSEndpoint:  cfg.TLSEndpoint,
		Morphing:     cfg.Morphing,
	}, nil
}

// FetchSubscriptionManifest fetches the JSON subscription manifest from the Control Plane Client API
// (`GET {baseURL}/api/client/v1/subscription/{token}`) and returns raw JSON for the mobile UI.
func FetchSubscriptionManifest(controlPlaneURL string, subToken string) (string, error) {
	return FetchSubscriptionManifestWithDevice(controlPlaneURL, subToken, "", "", "")
}

// FetchSubscriptionManifestWithDevice fetches the subscription manifest while registering/verifying
// the smartphone hardware ID against the per-subscription Device Limit (e.g. max 3 devices).
func FetchSubscriptionManifestWithDevice(controlPlaneURL, subToken, deviceID, deviceName, appVersion string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(controlPlaneURL), "/")
	tok := strings.TrimSpace(subToken)
	if base == "" || tok == "" {
		return "", errors.New("controlPlaneURL and subToken are required")
	}

	q := url.Values{}
	if strings.TrimSpace(deviceID) != "" {
		q.Set("device_id", strings.TrimSpace(deviceID))
		q.Set("platform", "android")
	}
	if strings.TrimSpace(deviceName) != "" {
		q.Set("device_name", strings.TrimSpace(deviceName))
	}
	if strings.TrimSpace(appVersion) != "" {
		q.Set("app_version", strings.TrimSpace(appVersion))
	}

	endpoint := fmt.Sprintf("%s/api/client/v1/subscription/%s", base, url.PathEscape(tok))
	if encoded := q.Encode(); encoded != "" {
		endpoint += "?" + encoded
	}

	httpClient := &http.Client{Timeout: 8 * time.Second}
	resp, err := httpClient.Get(endpoint)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return "", err
	}
	if resp.StatusCode != http.StatusOK {
		var errObj struct {
			Error string `json:"error"`
		}
		if json.Unmarshal(body, &errObj) == nil && errObj.Error != "" {
			return "", errors.New(errObj.Error)
		}
		return "", fmt.Errorf("subscription API HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return string(body), nil
}

// ResetSubscriptionDevices unbinds old smartphones from the subscription, keeping the current device bound.
func ResetSubscriptionDevices(controlPlaneURL, subToken, keepDeviceID, keepDeviceName string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(controlPlaneURL), "/")
	tok := strings.TrimSpace(subToken)
	if base == "" || tok == "" {
		return "", errors.New("controlPlaneURL and subToken are required")
	}
	payload, _ := json.Marshal(map[string]string{
		"keep_device_id":   keepDeviceID,
		"keep_device_name": keepDeviceName,
	})
	httpClient := &http.Client{Timeout: 8 * time.Second}
	resp, err := httpClient.Post(
		fmt.Sprintf("%s/api/client/v1/subscription/%s/devices/reset", base, url.PathEscape(tok)),
		"application/json",
		bytes.NewReader(payload),
	)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return "", err
	}
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("reset devices HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(body)))
	}
	return string(body), nil
}

// HostResolver allows Android Kotlin/Java (InetAddress.getAllByName) to resolve DNS hostnames
// via the native Android OS network stack, avoiding CGO-disabled Go 127.0.0.1:53 DNS hangs on Android!
type HostResolver interface {
	ResolveIPv4(host string) string
}

// MobileTunnel manages an active AstraVPN session inside Android VpnService (or iOS PacketTunnelProvider).
type MobileTunnel struct {
	mu          sync.Mutex
	protector   SocketProtector
	listener    StateListener
	resolver    HostResolver
	client      *engine.Client
	connectedAt time.Time
	wsEndpoint  string
	state       string
}

// NewMobileTunnel constructs a controller bound to Android's VpnService SocketProtector and StateListener.
func NewMobileTunnel(protector SocketProtector, listener StateListener) *MobileTunnel {
	return &MobileTunnel{
		protector: protector,
		listener:  listener,
		state:     "DISCONNECTED",
	}
}

// SetHostResolver attaches a native Android/iOS DNS resolver to bypass Go's /etc/resolv.conf fallback.
func (m *MobileTunnel) SetHostResolver(r HostResolver) {
	m.mu.Lock()
	m.resolver = r
	m.mu.Unlock()
}

// StartWithFD attaches AstraVPN to the TUN file descriptor returned by Android's
// `ParcelFileDescriptor.detachFd()` (or `.fd`), performs the X25519+PSK handshake
// (auto UDP -> TLS 1.3 fallback), and starts encrypted packet forwarding.
// SetWSEndpoint hands the stealth WebSocket tunnel (wss://host/ws/<random>) to the engine.
// Call it before PreHandshake; an empty value disables the fallback.
func (m *MobileTunnel) SetWSEndpoint(endpoint string) {
	m.mu.Lock()
	m.wsEndpoint = strings.TrimSpace(endpoint)
	m.mu.Unlock()
}

func (m *MobileTunnel) StartWithFD(uriOrJSON string, endpointOverride string, tunFD int) error {
	return m.StartWithFDAndMode(uriOrJSON, endpointOverride, "auto", tunFD)
}

// repairLoopbackTLS fixes old profiles that advertised a phone-local fallback while
// their primary endpoint was public. Preserve true loopback test profiles and WS URLs.
func repairLoopbackTLS(cfg *store.ClientProfileConfig) {
	tlsHost, port, err := net.SplitHostPort(strings.TrimSpace(cfg.TLSEndpoint))
	if err != nil || (tlsHost != "localhost" && (net.ParseIP(tlsHost) == nil || !net.ParseIP(tlsHost).IsLoopback())) {
		return
	}
	host, _, err := net.SplitHostPort(strings.TrimSpace(cfg.ServerEndpoint))
	if err != nil || host == "" || strings.EqualFold(host, "localhost") {
		return
	}
	if ip := net.ParseIP(host); ip != nil && (ip.IsLoopback() || ip.IsUnspecified()) {
		return
	}
	cfg.TLSEndpoint = net.JoinHostPort(host, port)
}

// PreHandshake establishes and authenticates the encrypted UDP or TLS/WSS session with the remote VPN server
// BEFORE Android calls VpnService.Builder.establish(). Follow up with ActivateTUN(tunFD) once Builder.establish() returns.
func (m *MobileTunnel) PreHandshake(uriOrJSON string, endpointOverride string, transportMode string) error {
	m.mu.Lock()
	oldCli := m.client
	m.client = nil
	m.connectedAt = time.Time{}
	m.mu.Unlock()

	if oldCli != nil {
		_ = oldCli.Close()
	}

	m.notify("CONNECTING", "Проверка профиля...")
	cfg, err := parseFlexibleConfig(uriOrJSON)
	if err != nil {
		m.notify("ERROR", err.Error())
		return err
	}

	repairLoopbackTLS(cfg)

	var protectFn func(fd int) error
	if m.protector != nil {
		protectFn = func(fd int) error {
			// Best-effort: before Builder.establish(), Android protect(fd) may return false while our package
			// is also excluded via addDisallowedApplication(packageName) once Builder.establish() runs.
			_ = m.protector.Protect(fd)
			return nil
		}
	}

	cli, err := engine.NewClientWithSocketProtector(cfg, endpointOverride, nil, protectFn)
	if err != nil {
		m.notify("ERROR", err.Error())
		return err
	}
	// Stealth WebSocket fallback: only the Control Plane knows the random path, so it arrives
	// inside the signed manifest rather than in the profile.
	m.mu.Lock()
	wsEP := m.wsEndpoint
	m.mu.Unlock()
	if wsEP != "" {
		cli.SetWSEndpoint(wsEP)
	}
	m.mu.Lock()
	res := m.resolver
	m.mu.Unlock()
	if res != nil {
		cli.SetHostResolver(func(h string) string {
			return res.ResolveIPv4(h)
		})
	}
	cli.SetTransportMode(transportMode)

	targetLabel := cfg.TLSEndpoint
	if targetLabel == "" {
		targetLabel = cfg.ServerEndpoint
	}

	// Inside the auto ladder (UDP -> TLS -> WS) one pass already tries three transports, so a
	// second full pass would only make the user wait twice for the same dead end. Give that one
	// pass enough room to reach the WebSocket rung (1.5 + 6 + 10 = 17.5 s) and stop there.
	ladderAvailable := transportMode == "auto" && wsEP != ""
	timeoutPerAttempt := handshakeTimeoutPerAttempt
	attempts := handshakeAttempts
	if ladderAvailable {
		timeoutPerAttempt = ladderHandshakeTimeout
		attempts = 1
	}

	// Otherwise: two attempts before surfacing an error. A single i/o timeout on a mobile network
	// is usually a bad moment (cell handover, first packet after idle), not a broken server —
	// users had to press ПУСК twice by hand for exactly this reason.
	var lastErr error
	for attempt := 1; attempt <= attempts; attempt++ {
		if attempt == 1 {
			m.notify("CONNECTING", fmt.Sprintf("Шифрованное рукопожатие (%s)...", targetLabel))
		} else {
			m.notify("CONNECTING", "Повторное подключение...")
		}
		lastErr = cli.Handshake(timeoutPerAttempt)
		if lastErr == nil {
			break
		}
		if isPermanentHandshakeError(lastErr) {
			break
		}
		time.Sleep(handshakeRetryDelay)
	}
	if lastErr != nil {
		_ = cli.Close()
		m.notify("ERROR", humanizeHandshakeError(lastErr, targetLabel))
		return lastErr
	}

	m.mu.Lock()
	if m.client != nil {
		_ = m.client.Close()
	}
	m.client = cli
	m.mu.Unlock()
	return nil
}

// ActivateTUN attaches the Android ParcelFileDescriptor.fd created by Builder.establish() to an already-authenticated
// PreHandshake client and starts bidirectional packet forwarding.
func (m *MobileTunnel) ActivateTUN(tunFD int) error {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()

	if cli == nil {
		return errors.New("client handshake not initialized")
	}

	fdDev, err := tun.WrapFD(tunFD, "astra-android0", cli.MTU())
	if err != nil {
		m.Stop()
		m.notify("ERROR", err.Error())
		return err
	}

	cli.AttachTUN(fdDev)
	if err := cli.StartForwarding(); err != nil {
		m.Stop()
		m.notify("ERROR", err.Error())
		return err
	}

	now := time.Now()
	m.mu.Lock()
	m.connectedAt = now
	m.mu.Unlock()
	transportLabel := strings.ToUpper(cli.ActiveTransport())
	if cli.ActiveFamily() == "ipv6" {
		transportLabel += ", IPv6" // visible in diagnostics: the IPv4 path was unusable
	}
	m.notify("CONNECTED", fmt.Sprintf("%s (%s)", cli.AssignedCIDR(), transportLabel))
	return nil
}

// StartWithFDAndMode allows explicitly choosing transportMode: "auto" (UDP -> TLS 443 fallback), "udp", or "tls".
func (m *MobileTunnel) StartWithFDAndMode(uriOrJSON string, endpointOverride string, transportMode string, tunFD int) error {
	if err := m.PreHandshake(uriOrJSON, endpointOverride, transportMode); err != nil {
		return err
	}
	if tunFD >= 0 {
		return m.ActivateTUN(tunFD)
	}
	return nil
}

// ActiveTransport returns "udp" or "tls" for the running mobile tunnel.
func (m *MobileTunnel) ActiveTransport() string {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return ""
	}
	return cli.ActiveTransport()
}

// ActiveFamily returns "ipv4" or "ipv6" for the remote address family used by
// the successful tunnel handshake. It is empty until a transport is established.
func (m *MobileTunnel) ActiveFamily() string {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return ""
	}
	return cli.ActiveFamily()
}

// Stop gracefully sends an encrypted disconnect frame and closes the tunnel.
func (m *MobileTunnel) Stop() {
	m.mu.Lock()
	cli := m.client
	m.client = nil
	m.mu.Unlock()

	if cli != nil {
		_ = cli.Close()
	}
	m.notify("DISCONNECTED", "Tunnel stopped")
}

// IsConnected reports whether the mobile tunnel is currently active.
func (m *MobileTunnel) IsConnected() bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.client != nil
}

// IsDead reports whether the active tunnel lost its transport or went silent past the
// keepalive watchdog. Android checks this and rebuilds the session instead of leaving a
// green "ЗАЩИЩЕНО" shield in front of a tunnel that no longer forwards packets.
func (m *MobileTunnel) IsDead() bool {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return false
	}
	return cli.IsDead()
}

// DeadReason exposes a non-sensitive enum-like cause for the latest tunnel loss.
func (m *MobileTunnel) DeadReason() string {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return "none"
	}
	return cli.DeadReason()
}

// SecondsSinceServerFrame returns how long the server has been silent, or -1 when no frame
// has arrived yet in this session.
func (m *MobileTunnel) SecondsSinceServerFrame() int64 {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return -1
	}
	last := cli.LastPong()
	if last.IsZero() {
		return -1
	}
	return int64(time.Since(last).Seconds())
}

// PingRTTMillis returns the latest authenticated keepalive round-trip time, or zero before the
// first reply in this tunnel session.
func (m *MobileTunnel) PingRTTMillis() int64 {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return 0
	}
	return cli.PingRTTMillis()
}

// GetRxBytes returns total decrypted bytes received from server in the current session.
func (m *MobileTunnel) GetRxBytes() int64 {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return 0
	}
	rx, _ := cli.Stats()
	return int64(rx)
}

// GetTxBytes returns total encrypted bytes sent to server in the current session.
func (m *MobileTunnel) GetTxBytes() int64 {
	m.mu.Lock()
	cli := m.client
	m.mu.Unlock()
	if cli == nil {
		return 0
	}
	_, tx := cli.Stats()
	return int64(tx)
}

// UptimeSeconds returns seconds elapsed since tunnel connection was established.
func (m *MobileTunnel) UptimeSeconds() int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.client == nil || m.connectedAt.IsZero() {
		return 0
	}
	return int64(time.Since(m.connectedAt).Seconds())
}

func (m *MobileTunnel) notify(state, detail string) {
	m.state = state
	if m.listener != nil {
		m.listener.OnStateChanged(state, detail)
	}
}

func parseFlexibleConfig(input string) (*store.ClientProfileConfig, error) {
	trimmed := strings.TrimSpace(input)
	if strings.HasPrefix(trimmed, "astra://") {
		return store.ParseAstraURI(trimmed)
	}
	var cfg store.ClientProfileConfig
	if err := json.Unmarshal([]byte(trimmed), &cfg); err != nil {
		return nil, fmt.Errorf("invalid AstraVPN URI or JSON config: %w", err)
	}
	return &cfg, nil
}

// Handshake retry policy. Mobile carriers routinely drop the first TCP handshake after an
// idle period or a cell handover; retrying once turns a scary red error into a 2-second delay.
const (
	handshakeAttempts          = 2
	handshakeTimeoutPerAttempt = 15 * time.Second
	handshakeRetryDelay        = 1500 * time.Millisecond
)

// The per-rung budgets (UDP 1.5 s -> TLS 6 s -> stealth WebSocket 10 s) live in
// internal/engine/client.go, next to the code that walks the ladder. All this layer has to
// know is how long one whole pass may take:
//
//	1.5 + 6 + 10 = 17.5 s of handshake, plus DNS and socket setup.
const ladderHandshakeTimeout = 25 * time.Second

// isPermanentHandshakeError reports errors that retrying cannot fix (bad key, disabled peer,
// mismatched protocol) so the second attempt is not wasted on them.
func isPermanentHandshakeError(err error) bool {
	if err == nil {
		return false
	}
	msg := strings.ToLower(err.Error())
	for _, marker := range []string{
		"unauthorized", "forbidden", "invalid key", "bad key", "unknown peer",
		"peer not found", "protocol version", "expired", "quota", "blocked",
	} {
		if strings.Contains(msg, marker) {
			return true
		}
	}
	return false
}

// humanizeHandshakeError turns raw transport failures into something a phone user can act on.
func humanizeHandshakeError(err error, target string) string {
	if err == nil {
		return ""
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "i/o timeout") || strings.Contains(msg, "timeout"):
		return fmt.Sprintf("Сервер не ответил (%s). Проверьте связь и нажмите ПУСК ещё раз", target)
	case strings.Contains(msg, "connection refused"):
		return fmt.Sprintf("Сервер отклонил подключение (%s). Попробуйте позже", target)
	case strings.Contains(msg, "no such host") || strings.Contains(msg, "dns"):
		return "Не удалось определить адрес сервера — проверьте интернет"
	case strings.Contains(msg, "network is unreachable") || strings.Contains(msg, "no route"):
		return "Нет доступа в сеть — включите мобильные данные или Wi-Fi"
	case strings.Contains(msg, "reset by peer") || strings.Contains(msg, "broken pipe"):
		return "Соединение прервано. Нажмите ПУСК, чтобы подключиться заново"
	default:
		return err.Error()
	}
}
