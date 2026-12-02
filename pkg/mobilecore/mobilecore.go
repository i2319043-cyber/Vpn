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

// MobileTunnel manages an active AstraVPN session inside Android VpnService (or iOS PacketTunnelProvider).
type MobileTunnel struct {
	mu          sync.Mutex
	protector   SocketProtector
	listener    StateListener
	client      *engine.Client
	connectedAt time.Time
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

// StartWithFD attaches AstraVPN to the TUN file descriptor returned by Android's
// `ParcelFileDescriptor.detachFd()` (or `.fd`), performs the X25519+PSK handshake
// (auto UDP -> TLS 1.3 fallback), and starts encrypted packet forwarding.
func (m *MobileTunnel) StartWithFD(uriOrJSON string, endpointOverride string, tunFD int) error {
	return m.StartWithFDAndMode(uriOrJSON, endpointOverride, "auto", tunFD)
}

// PreHandshake establishes and authenticates the encrypted UDP or TLS/WSS session with the remote VPN server
// BEFORE Android calls VpnService.Builder.establish(). Follow up with ActivateTUN(tunFD) once Builder.establish() returns.
func (m *MobileTunnel) PreHandshake(uriOrJSON string, endpointOverride string, transportMode string) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	if m.client != nil {
		_ = m.client.Close()
		m.client = nil
	}

	m.notify("CONNECTING", "Проверка профиля...")
	cfg, err := parseFlexibleConfig(uriOrJSON)
	if err != nil {
		m.notify("ERROR", err.Error())
		return err
	}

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
	cli.SetTransportMode(transportMode)

	m.notify("CONNECTING", "Шифрованное рукопожатие с сервером...")
	if err := cli.Handshake(10 * time.Second); err != nil {
		_ = cli.Close()
		m.notify("ERROR", err.Error())
		return err
	}

	m.client = cli
	return nil
}

// ActivateTUN attaches the Android ParcelFileDescriptor.fd created by Builder.establish() to an already-authenticated
// PreHandshake client and starts bidirectional packet forwarding.
func (m *MobileTunnel) ActivateTUN(tunFD int) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	if m.client == nil {
		return errors.New("client handshake not initialized")
	}

	fdDev, err := tun.WrapFD(tunFD, "astra-android0", m.client.MTU())
	if err != nil {
		_ = m.client.Close()
		m.client = nil
		m.notify("ERROR", err.Error())
		return err
	}

	m.client.AttachTUN(fdDev)
	if err := m.client.StartForwarding(); err != nil {
		_ = m.client.Close()
		m.client = nil
		m.notify("ERROR", err.Error())
		return err
	}

	m.connectedAt = time.Now()
	m.notify("CONNECTED", fmt.Sprintf("%s (%s)", m.client.AssignedCIDR(), strings.ToUpper(m.client.ActiveTransport())))
	return nil
}

// StartWithFDAndMode allows explicitly choosing transportMode: "auto" (UDP -> TLS 443 fallback), "udp", or "tls".
func (m *MobileTunnel) StartWithFDAndMode(uriOrJSON string, endpointOverride string, transportMode string, tunFD int) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	if m.client != nil {
		_ = m.client.Close()
		m.client = nil
	}

	m.notify("CONNECTING", "Parsing profile and initializing TUN descriptor")
	cfg, err := parseFlexibleConfig(uriOrJSON)
	if err != nil {
		m.notify("ERROR", err.Error())
		return err
	}

	var protectFn func(fd int) error
	if m.protector != nil {
		protectFn = func(fd int) error {
			// Best-effort socket protection: our own package is already excluded via addDisallowedApplication(),
			// and calling VpnService.protect(fd) BEFORE Builder.establish() returns false on Android!
			_ = m.protector.Protect(fd)
			return nil
		}
	}

	// 1. Perform full TCP/TLS/WSS/UDP + X25519 cryptographic handshake BEFORE claiming the Android TUN FD
	// so DNS & socket routing are 100% native and zero stale VPN key icons ever appear on failure!
	cli, err := engine.NewClientWithSocketProtector(cfg, endpointOverride, nil, protectFn)
	if err != nil {
		m.notify("ERROR", err.Error())
		return err
	}
	cli.SetTransportMode(transportMode)

	m.notify("CONNECTING", "Cryptographic X25519 + WSS handshake...")
	if err := cli.Handshake(10 * time.Second); err != nil {
		_ = cli.Close()
		m.notify("ERROR", err.Error())
		return err
	}

	// 2. Only attach the established OS TUN descriptor after the server handshake succeeded!
	if tunFD >= 0 {
		fdDev, err := tun.WrapFD(tunFD, "astra-android0", cfg.MTU)
		if err != nil {
			_ = cli.Close()
			m.notify("ERROR", err.Error())
			return err
		}
		cli.AttachTUN(fdDev)
	}

	if err := cli.StartForwarding(); err != nil {
		_ = cli.Close()
		m.notify("ERROR", err.Error())
		return err
	}

	m.client = cli
	m.connectedAt = time.Now()
	m.notify("CONNECTED", fmt.Sprintf("%s (%s)", cli.AssignedCIDR(), strings.ToUpper(cli.ActiveTransport())))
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
