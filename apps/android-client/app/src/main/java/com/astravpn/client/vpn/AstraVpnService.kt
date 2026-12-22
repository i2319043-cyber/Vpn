package com.astravpn.client.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.astravpn.client.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.astravpn.client.data.ClientPreferences
import com.astravpn.client.data.DiagnosticLog
import mobilecore.HostResolver
import mobilecore.MobileTunnel
import mobilecore.Mobilecore
import mobilecore.SocketProtector
import mobilecore.StateListener
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.coroutines.coroutineContext

private fun addressFamilyLabel(value: String?): String = when (value?.trim()?.lowercase()) {
    "ipv4" -> "IPv4"
    "ipv6" -> "IPv6"
    else -> ""
}

data class TunnelRuntimeStats(
    val state: String = "DISCONNECTED",
    val detail: String = "",
    val transport: String = "auto",
    // Address family of the actual remote socket that completed the tunnel handshake.
    val addressFamily: String = "",
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxBps: Long = 0L,
    val txBps: Long = 0L,
    val uptimeSec: Long = 0L,
    val killSwitchActive: Boolean = false,
    // Seconds since the last frame arrived from the server (-1 = none yet).
    // Surfaced so the UI can warn before the watchdog tears the tunnel down.
    val serverSilenceSec: Long = -1L,
    // RTT of the latest authenticated keepalive over the actual active tunnel transport (0 = not measured yet).
    val pingRttMs: Int = 0
)

/**
 * Production Android VpnService supporting:
 * 1. Dual-Transport (UDP -> TCP/TLS 1.3 Fallback on port 443/8443)
 * 2. Per-App Split Tunneling (`addDisallowedApplication`)
 * 3. Kill Switch / Fail-Closed (`allowBypass` disabled unless split-tunneling)
 * 4. Seamless Auto-Reconnect via ConnectivityManager.NetworkCallback (Wi-Fi <-> LTE handoff)
 */
class AstraVpnService : VpnService(), SocketProtector, StateListener, HostResolver {

    companion object {
        const val ACTION_CONNECT = "com.astravpn.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.astravpn.vpn.ACTION_DISCONNECT"
        const val EXTRA_ASTRA_URI = "extra_astra_uri"
        const val EXTRA_TRANSPORT_MODE = "extra_transport_mode" // "auto", "udp", "tls"
        const val EXTRA_KILL_SWITCH = "extra_kill_switch"
        const val EXTRA_SPLIT_APPS = "extra_disallowed_packages"
        // true = tunnel only the listed apps (allow-list), false = tunnel everything except them
        const val EXTRA_SPLIT_ALLOWLIST = "extra_split_allowlist"

        /** wss://host/ws/<random> — last-resort transport when UDP and direct TLS are blocked. */
        const val EXTRA_WS_ENDPOINT = "extra_ws_endpoint"

        private const val CHANNEL_ID = "astravpn_tunnel_channel"
        private const val NOTIFICATION_ID = 1001

        private val _runtimeState = MutableStateFlow(TunnelRuntimeStats())
        val runtimeState: StateFlow<TunnelRuntimeStats> = _runtimeState
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var mobileTunnel: MobileTunnel? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var connectJob: Job? = null
    private val tunnelMutex = Mutex()
    private val networkRecoverySignals = Channel<Unit>(Channel.CONFLATED)
    private var lastDefaultNetwork: Network? = null
    private var telemetryJob: Job? = null

    // Saved session desired config for automatic Wi-Fi <-> LTE reconnection
    private var activeAstraUri: String = ""
    private var activeTransportMode: String = "auto"
    private var activeKillSwitch: Boolean = true
    private var activeExcludedApps: List<String> = emptyList()
    // false = "всё через VPN, кроме выбранных"; true = "только выбранные через VPN"
    private var activeSplitAllowlist: Boolean = false
    private var activeWsEndpoint: String = ""
    @Volatile private var userRequestedStop: Boolean = false


    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        // Registered as a default-network callback, so these events describe the route used by
        // ordinary app sockets rather than every simultaneously available Internet network.
        override fun onAvailable(network: Network) {
            val previous = lastDefaultNetwork
            lastDefaultNetwork = network
            DiagnosticLog.record(
                this@AstraVpnService,
                "vpn.network.available",
                "route_changed" to (previous != null && previous != network)
            )
            val hasInternet = connectivityManager?.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            if (hasInternet) signalNetworkRecovery()
        }

        override fun onLost(network: Network) {
            val wasDefault = lastDefaultNetwork == network
            if (wasDefault) lastDefaultNetwork = null
            DiagnosticLog.record(this@AstraVpnService, "vpn.network.lost", "was_default" to wasDefault)
            if (wasDefault) signalNetworkRecovery()
        }

        override fun onUnavailable() {
            DiagnosticLog.record(this@AstraVpnService, "vpn.network.unavailable")
            signalNetworkRecovery()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            DiagnosticLog.record(
                this@AstraVpnService,
                "vpn.network.capabilities_changed",
                "validated" to validated,
                "wifi" to networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                "cellular" to networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                "ethernet" to networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
            if (hasInternet && network == lastDefaultNetwork) signalNetworkRecovery()
        }
    }

    private fun signalNetworkRecovery() {
        // Do not tear down a working tunnel merely because Android reports a network event.
        // Its watchdog handles an actually dead transport. While connecting/reconnecting, wake
        // the bounded backoff so recovery does not wait out the full delay after LTE returns.
        if (!VpnReconnectPolicy.shouldWakeRetryLoop(
                userRequestedStop = userRequestedStop,
                hasSavedProfile = activeAstraUri.isNotBlank(),
                tunnelConnected = _runtimeState.value.state == "CONNECTED"
            )
        ) return
        networkRecoverySignals.trySend(Unit)
    }

    private fun beginConnectLoop(trigger: String = "initial") {
        connectJob?.cancel()
        connectJob = serviceScope.launch {
            DiagnosticLog.record(this@AstraVpnService, "vpn.connect_loop.started", "trigger" to trigger)
            var delayMs = VpnReconnectPolicy.INITIAL_RETRY_DELAY_MS
            var attempt = 0
            while (isActive && !userRequestedStop) {
                attempt++
                DiagnosticLog.record(
                    this@AstraVpnService,
                    "vpn.attempt.started",
                    "attempt" to attempt,
                    "trigger" to trigger,
                    "requested_transport" to activeTransportMode
                )
                val connected = tunnelMutex.withLock {
                    coroutineContext.ensureActive()
                    establishTunnel(activeAstraUri, activeTransportMode, activeKillSwitch, activeExcludedApps, activeSplitAllowlist)
                }
                coroutineContext.ensureActive()
                DiagnosticLog.record(
                    this@AstraVpnService,
                    "vpn.attempt.result",
                    "attempt" to attempt,
                    "connected" to connected
                )
                if (connected || userRequestedStop) break
                DiagnosticLog.record(
                    this@AstraVpnService,
                    "vpn.reconnect.scheduled",
                    "attempt" to attempt,
                    "delay_ms" to delayMs,
                    "trigger" to trigger
                )
                _runtimeState.value = TunnelRuntimeStats(
                    state = "CONNECTING", detail = "Нет соединения — повтор через ${delayMs / 1000} с",
                    transport = activeTransportMode, killSwitchActive = false
                )
                updateNotification("Нет соединения — повторное подключение")
                val networkWokeRetry = withTimeoutOrNull(delayMs) {
                    networkRecoverySignals.receive()
                    true
                } ?: false
                delayMs = VpnReconnectPolicy.nextDelayAfterFailure(delayMs, networkWokeRetry)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mobileTunnel = Mobilecore.newMobileTunnel(this, this).also {
            it.setHostResolver(this)
        }
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun resolveIPv4(host: String?): String {
        val h = host?.trim().orEmpty()
        if (h.isEmpty()) return ""
        val resolution = runCatching {
            val addrs = InetAddress.getAllByName(h)
            (addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull())?.hostAddress.orEmpty()
        }
        DiagnosticLog.record(
            this,
            "vpn.host_resolution",
            "host" to DiagnosticLog.host(h),
            "resolved" to !resolution.getOrNull().isNullOrBlank(),
            "error_type" to resolution.exceptionOrNull()?.javaClass?.simpleName.orEmpty()
        )
        return resolution.getOrDefault("")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                userRequestedStop = false
                activeAstraUri = intent.getStringExtra(EXTRA_ASTRA_URI).orEmpty()
                activeTransportMode = intent.getStringExtra(EXTRA_TRANSPORT_MODE) ?: "auto"
                activeKillSwitch = intent.getBooleanExtra(EXTRA_KILL_SWITCH, true)
                activeExcludedApps = intent.getStringArrayListExtra(EXTRA_SPLIT_APPS).orEmpty()
                activeSplitAllowlist = intent.getBooleanExtra(EXTRA_SPLIT_ALLOWLIST, false)
                val prefs = ClientPreferences(this)
                val incomingWs = intent.getStringExtra(EXTRA_WS_ENDPOINT).orEmpty()
                if (incomingWs.isNotBlank()) {
                    prefs.cachedWsEndpoint = incomingWs
                }
                activeWsEndpoint = incomingWs.ifBlank { prefs.cachedWsEndpoint }
                DiagnosticLog.record(
                    this,
                    "vpn.service.connect_received",
                    "transport" to activeTransportMode,
                    "kill_switch" to activeKillSwitch,
                    "split_app_count" to activeExcludedApps.size,
                    "astra_uri_present" to activeAstraUri.isNotBlank(),
                    "ws_endpoint_configured" to activeWsEndpoint.isNotBlank(),
                    "ws_host" to if (activeWsEndpoint.isNotBlank()) DiagnosticLog.host(activeWsEndpoint) else "none"
                )

                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Подключение к AstraVPN..."),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                    )
                } else {
                    startForeground(NOTIFICATION_ID, buildNotification("Подключение к AstraVPN..."))
                }
                registerAutoReconnectMonitor()

                beginConnectLoop()
            }
            ACTION_DISCONNECT -> {
                DiagnosticLog.record(this, "vpn.user_disconnect_requested")
                userRequestedStop = true
                connectJob?.cancel()
                connectJob = null
                unregisterAutoReconnectMonitor()
                // Run stopTunnel on IO thread so ANR never occurs on Android Main Thread!
                serviceScope.launch {
                    tunnelMutex.withLock {
                        if (userRequestedStop) stopTunnel()
                    }
                    withContext(Dispatchers.Main) {
                        if (!userRequestedStop) return@withContext
                        // Не оставляем в шторке «Защищено» после выключения: сначала честный
                        // текст, затем снимаем постоянное уведомление.
                        runCatching { updateNotification("VPN выключен — защиты нет") }
                        runCatching {
                            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
                        }
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                        runCatching { stopSelf() }
                    }
                }
            }
        }
        return START_STICKY
    }

    private suspend fun establishTunnel(
        astraUri: String,
        transportMode: String,
        killSwitch: Boolean,
        disallowedPackages: List<String>,
        splitAllowlist: Boolean = false
    ): Boolean {
        var stage = "initialize"
        DiagnosticLog.record(
            this,
            "vpn.establish.started",
            "requested_transport" to transportMode,
            "kill_switch" to killSwitch,
            "split_app_count" to disallowedPackages.size,
            "wss_endpoint_configured" to activeWsEndpoint.isNotBlank()
        )
        try {
            _runtimeState.value = TunnelRuntimeStats(
                state = "CONNECTING",
                detail = "Подключение к серверу...",
                transport = transportMode,
                killSwitchActive = false
            )

            // Tear down any previous TUN interface BEFORE handshake so system DNS & sockets use clean LTE/Wi-Fi
            runCatching { vpnInterface?.close() }
            vpnInterface = null

            stage = "parse_profile"
            val preview = Mobilecore.parseProfileForBuilder(astraUri)
            val tunEngine = mobileTunnel ?: throw IllegalStateException("MobileTunnel engine not initialized")
            DiagnosticLog.record(this, "vpn.profile.parsed", "mtu" to preview.mtu)

            // The stealth WebSocket path is the last rung of the ladder (UDP -> TLS -> WSS).
            // It must be set before the handshake, otherwise the engine cannot escalate to it.
            // START_STICKY restarts skip onStartCommand, so fall back to the cached value.
            val wsForAttempt = activeWsEndpoint.ifBlank { ClientPreferences(this).cachedWsEndpoint }
            stage = "configure_engine"
            tunEngine.setWSEndpoint(wsForAttempt)

            // Step 1: Complete X25519 + WSS/TLS/UDP handshake over real network BEFORE Builder.establish()!
            stage = "preHandshake"
            DiagnosticLog.record(
                this,
                "vpn.preHandshake.started",
                "requested_transport" to transportMode,
                "ws_endpoint_configured" to wsForAttempt.isNotBlank(),
                "ws_host" to if (wsForAttempt.isNotBlank()) DiagnosticLog.host(wsForAttempt) else "none",
                "wss_dial_strategy" to "legacy_hostname_ab"
            )
            tunEngine.preHandshake(astraUri, "", transportMode)
            DiagnosticLog.record(
                this,
                "vpn.preHandshake.completed",
                "active_transport" to tunEngine.activeTransport().ifBlank { transportMode }
            )
            try {
                coroutineContext.ensureActive()
            } catch (e: CancellationException) {
                tunEngine.stop()
                throw e
            }

            // Step 2: Handshake succeeded! Now create Android TUN interface & exclude our own app sockets
            stage = "configure_tun"
            DiagnosticLog.record(this, "vpn.tun.configuration_started")
            val builder = Builder()
                .setSession("AstraVPN (${preview.profileName})")
                .setMtu(preview.mtu.toInt())
                .addAddress(preview.assignedIP, preview.subnetPrefix.toInt())
                .addRoute("0.0.0.0", 0)
                .setBlocking(false)

            // The current server data plane and peer-address validation support IPv4 only. If
            // the user enabled Kill Switch, route IPv6 into the VPN as well so Android cannot
            // silently send it over the carrier/Wi-Fi path. Until server-side IPv6 is implemented,
            // those packets fail closed inside the tunnel instead of leaking outside it.
            if (killSwitch) {
                builder.addAddress("fd00:6173:7472::2", 128)
                builder.addRoute("::", 0)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            if (!killSwitch) {
                builder.allowBypass()
            }

            preview.dnscsv.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { dns -> builder.addDnsServer(dns) }

            // Always exclude our own package AND every Admin edition (demo `com.astravpn.admin`
            // and commercial `com.astravpn.pro.admin`) so the active WSS/TLS/UDP socket and
            // Control Plane requests never loop back into TUN!
            runCatching { builder.addDisallowedApplication(packageName) }
            runCatching { builder.addDisallowedApplication("com.astravpn.admin") }
            runCatching { builder.addDisallowedApplication("com.astravpn.pro.admin") }
            runCatching { builder.addDisallowedApplication("com.astravpn.client") }
            runCatching { builder.addDisallowedApplication("com.astravpn.pro") }

            if (splitAllowlist && disallowedPackages.isNotEmpty()) {
                // Allow-list mode ("только выбранные приложения через VPN"): everything else
                // stays on the carrier network, so banking apps never see the tunnel.
                disallowedPackages.forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                }
            } else {
                disallowedPackages.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            }

            stage = "create_tun"
            DiagnosticLog.record(this, "vpn.tun.establish_started")
            val pfd = builder.establish()
                ?: throw IllegalStateException("Android VpnService.Builder.establish() returned null")
            vpnInterface = pfd
            DiagnosticLog.record(this, "vpn.tun.established")

            // Step 3: Attach the established TUN FD and start bidirectional encrypted packet forwarding
            stage = "activate_tun"
            DiagnosticLog.record(this, "vpn.activateTUN.started")
            tunEngine.activateTUN(pfd.fd.toLong())
            DiagnosticLog.record(this, "vpn.activateTUN.completed")
            stage = "start_telemetry"
            val negotiated = tunEngine.activeTransport().uppercase()
            val addressFamily = addressFamilyLabel(tunEngine.activeFamily())
            val familySuffix = addressFamily.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            updateNotification("Защищено ($negotiated$familySuffix) · ${preview.assignedIP}")
            startTelemetryLoop(preview.assignedIP, negotiated)
            DiagnosticLog.record(
                this,
                "vpn.connection.established",
                "transport" to negotiated,
                "address_family" to addressFamily,
                "kill_switch" to killSwitch
            )
            return true
        } catch (e: CancellationException) {
            DiagnosticLog.record(
                this,
                "vpn.establish.cancelled",
                "stage" to stage,
                "error_type" to e.javaClass.simpleName
            )
            throw e
        } catch (e: Throwable) {
            DiagnosticLog.record(
                this,
                "vpn.establish.failed",
                "stage" to stage,
                "error_type" to e.javaClass.simpleName,
                "reason" to e.message
            )
            telemetryJob?.cancel()
            telemetryJob = null
            runCatching { mobileTunnel?.stop() }
            runCatching { vpnInterface?.close() }
            vpnInterface = null
            val errMsg = e.message ?: e.javaClass.simpleName
            _runtimeState.value = TunnelRuntimeStats(
                state = "ERROR",
                detail = errMsg,
                killSwitchActive = false
            )
            updateNotification("Не удалось подключить VPN. Проверьте интернет и повторите подключение.")
            return false
        }
    }

    private fun registerAutoReconnectMonitor() {
        if (networkCallbackRegistered) return
        lastDefaultNetwork = connectivityManager?.activeNetwork
        runCatching {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }.onSuccess {
            DiagnosticLog.record(this, "vpn.network_monitor.registered")
        }.onFailure { error ->
            DiagnosticLog.record(
                this,
                "vpn.network_monitor.registration_failed",
                "error_type" to error.javaClass.simpleName
            )
        }
    }

    private fun unregisterAutoReconnectMonitor() {
        if (!networkCallbackRegistered) return
        runCatching {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
            networkCallbackRegistered = false
            lastDefaultNetwork = null
        }
    }

    private fun startTelemetryLoop(assignedIp: String, negotiatedProto: String) {
        telemetryJob?.cancel()
        // Note: assigning to the backing field (not via a local) so the watchdog branch can
        // clear it before scheduling a rebuild that will call this function again.
        telemetryJob = serviceScope.launch {
            var prevRx = mobileTunnel?.rxBytes ?: 0L
            var prevTx = mobileTunnel?.txBytes ?: 0L
            while (isActive && !userRequestedStop) {
                delay(1000)
                val tun = mobileTunnel ?: break
                val tunnelDead = tun.isDead

                // Rebuild after either a latched transport failure/server disconnect or an
                // unexpectedly cleared native session. Previously the loop condition exited
                // silently when IsConnected became false, so no reconnect was ever scheduled.
                if (tunnelDead || !tun.isConnected) {
                    DiagnosticLog.record(
                        this@AstraVpnService,
                        "vpn.connection.lost",
                        "transport_dead" to tunnelDead,
                        "transport_connected" to tun.isConnected,
                        "dead_reason" to runCatching { tun.deadReason() }.getOrDefault("unknown"),
                        "active_transport" to runCatching { tun.activeTransport() }.getOrDefault("unknown"),
                        "server_silence_sec" to runCatching { tun.secondsSinceServerFrame() }.getOrDefault(-1L),
                        // txBytes includes encrypted keepalives; rxBytes counts only server frames
                        // that passed AEAD validation. Together they distinguish a client write
                        // stall from an unanswered/unread server reply on the next device report.
                        "client_tx_bytes" to tun.txBytes,
                        "client_rx_bytes" to tun.rxBytes,
                        "connection_uptime_sec" to runCatching { tun.uptimeSeconds() }.getOrDefault(-1L)
                    )
                    runCatching { tun.stop() }
                    runCatching { vpnInterface?.close() }
                    vpnInterface = null
                    _runtimeState.value = _runtimeState.value.copy(
                        state = "RECONNECTING",
                        detail = "Соединение потеряно — переподключение..."
                    )
                    updateNotification("Переподключение...")
                    // Rebuild from a fresh coroutine: this one is about to end, and a rebuild
                    // started inside it would be cancelled by the next startTelemetryLoop().
                    val shouldRebuild = !userRequestedStop && activeAstraUri.isNotEmpty()
                    telemetryJob = null
                    if (shouldRebuild) {
                        beginConnectLoop(trigger = "transport_lost")
                    }
                    return@launch
                }

                val curRx = tun.rxBytes
                val curTx = tun.txBytes
                val dRx = (curRx - prevRx).coerceAtLeast(0L)
                val dTx = (curTx - prevTx).coerceAtLeast(0L)
                prevRx = curRx
                prevTx = curTx
                val silence = runCatching { tun.secondsSinceServerFrame() }.getOrDefault(-1L)

                val cur = _runtimeState.value
                _runtimeState.value = cur.copy(
                    state = "CONNECTED",
                    detail = "$assignedIp ($negotiatedProto)",
                    transport = tun.activeTransport().ifEmpty { activeTransportMode },
                    addressFamily = addressFamilyLabel(tun.activeFamily()),
                    rxBytes = curRx,
                    txBytes = curTx,
                    rxBps = dRx,
                    txBps = dTx,
                    uptimeSec = tun.uptimeSeconds(),
                    killSwitchActive = activeKillSwitch,
                    serverSilenceSec = silence,
                    pingRttMs = runCatching { tun.pingRTTMillis().toInt().coerceAtLeast(0) }.getOrDefault(0)
                )
            }
        }
    }

    private fun stopTunnel() {
        DiagnosticLog.record(this, "vpn.tunnel.stopping", "user_requested" to userRequestedStop)
        telemetryJob?.cancel()
        telemetryJob = null
        mobileTunnel?.stop()
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        _runtimeState.value = TunnelRuntimeStats(state = "DISCONNECTED")
    }

    override fun protect(fd: Long): Boolean {
        return super.protect(fd.toInt())
    }

    override fun onStateChanged(state: String?, detail: String?) {
        val tun = mobileTunnel
        val nextState = state ?: "DISCONNECTED"
        val nextDetail = detail.orEmpty()
        val previous = _runtimeState.value
        if (previous.state != nextState || previous.detail != nextDetail) {
            DiagnosticLog.record(
                this,
                "vpn.native_state_changed",
                "previous_state" to previous.state,
                "state" to nextState,
                "transport" to tun?.activeTransport().orEmpty().ifEmpty { activeTransportMode },
                "detail" to nextDetail
            )
        }
        _runtimeState.value = TunnelRuntimeStats(
            state = nextState,
            detail = nextDetail,
            transport = tun?.activeTransport().orEmpty().ifEmpty { activeTransportMode },
            addressFamily = runCatching { addressFamilyLabel(tun?.activeFamily()) }.getOrDefault(""),
            rxBytes = tun?.rxBytes ?: 0L,
            txBytes = tun?.txBytes ?: 0L,
            uptimeSec = tun?.uptimeSeconds() ?: 0L,
            killSwitchActive = activeKillSwitch,
            serverSilenceSec = runCatching { tun?.secondsSinceServerFrame() ?: -1L }.getOrDefault(-1L),
            pingRttMs = runCatching { tun?.pingRTTMillis()?.toInt()?.coerceAtLeast(0) ?: 0 }.getOrDefault(0)
        )
    }

    override fun onRevoke() {
        DiagnosticLog.record(this, "vpn.permission.revoked")
        userRequestedStop = true
        connectJob?.cancel()
        connectJob = null
        unregisterAutoReconnectMonitor()
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        val tun = mobileTunnel
        val pfd = vpnInterface
        vpnInterface = null
        _runtimeState.value = TunnelRuntimeStats(state = "DISCONNECTED")
        Thread {
            runCatching { tun?.stop() }
            runCatching { pfd?.close() }
        }.start()
        super.onRevoke()
    }

    override fun onDestroy() {
        DiagnosticLog.record(this, "vpn.service.destroyed", "state" to _runtimeState.value.state)
        connectJob?.cancel()
        connectJob = null
        unregisterAutoReconnectMonitor()
        // If the system kills the service (low memory, force stop, swipe from recents), the
        // ongoing notification must go with it — otherwise the shade keeps claiming "Защищено".
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        val tun = mobileTunnel
        val pfd = vpnInterface
        vpnInterface = null
        serviceScope.cancel()
        Thread {
            runCatching { tun?.stop() }
            runCatching { pfd?.close() }
        }.start()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AstraVPN Tunnel Status",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AstraVPN")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }
}
