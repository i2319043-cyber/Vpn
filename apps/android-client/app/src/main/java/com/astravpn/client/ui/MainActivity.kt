package com.astravpn.client.ui

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import java.net.HttpURLConnection
import java.net.URL
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.client.BuildConfig
import com.astravpn.client.data.AppUpdateMetadata
import com.astravpn.client.data.ClientPreferences
import com.astravpn.client.data.InAppApkUpdater
import com.astravpn.client.data.InstalledAppLite
import com.astravpn.client.data.NodeLatencyProbe
import com.astravpn.client.data.RuPreset
import com.astravpn.client.data.SubscriptionExpiry
import com.astravpn.client.data.SubscriptionManifest
import com.astravpn.client.data.SubscriptionRepository
import com.astravpn.client.data.VpnNodeItem
import com.astravpn.client.vpn.AstraVpnService
import com.astravpn.client.vpn.TunnelRuntimeStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val incomingDeepLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        incomingDeepLink.value = intent?.data?.toString()
        requestNotificationPermissionIfNeeded()
        setContent {
            val cyberScheme = darkColorScheme(
                primary = CyberCyan,
                secondary = CyberEmeraldBright,
                background = CyberBgTop,
                surface = Color(0xFF0D162B)
            )
            MaterialTheme(colorScheme = cyberScheme) {
                AstraVpnFlagshipApp(initialDeepLink = incomingDeepLink.value)
            }
        }
    }

    /**
     * Android 13+ hides the VPN status notification (and its "Отключить" button) until the user
     * grants POST_NOTIFICATIONS — ask once on first launch so the tunnel is never silent.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    /** Telegram bot buttons & QR links may arrive while the app is already open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = intent.data?.toString()
        if (!uri.isNullOrBlank()) incomingDeepLink.value = uri
    }
}

private fun openExternalUrl(context: Context, url: String) {
    val clean = url.trim()
    if (clean.isBlank()) return
    val target = if (clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("tg://")) {
        clean
    } else {
        "https://$clean"
    }
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun readClipboardText(context: Context): String {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
    val clip = cm.primaryClip ?: return ""
    if (clip.itemCount == 0) return ""
    return clip.getItemAt(0).coerceToText(context)?.toString().orEmpty().trim()
}

private enum class BottomTab(val title: String, val badgeGlyph: String) {
    TUNNEL("Туннель", "⚡"),
    LOCATIONS("Локации", "🌍"),
    PROFILE("Профиль", "🛡")
}

@Composable
fun AstraVpnFlagshipApp(initialDeepLink: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ClientPreferences(context) }
    val repo = remember { SubscriptionRepository() }
    val tunnelStats by AstraVpnService.runtimeState.collectAsState()

    var currentTab by remember { mutableStateOf(BottomTab.TUNNEL) }
    var controlPlaneUrl by remember { mutableStateOf(prefs.controlPlaneUrl) }
    var subToken by remember { mutableStateOf(prefs.subToken) }
    var transportMode by remember { mutableStateOf(prefs.transportMode) }
    var killSwitchEnabled by remember { mutableStateOf(prefs.killSwitch) }
    var autoStartOnBoot by remember { mutableStateOf(prefs.autoStartOnBoot) }
    var excludedApps by remember { mutableStateOf(prefs.excludedApps) }

    var manifest by remember { mutableStateOf<SubscriptionManifest?>(null) }
    var selectedNode by remember { mutableStateOf<VpnNodeItem?>(null) }
    var availableUpdate by remember { mutableStateOf<AppUpdateMetadata?>(null) }
    var updateProgressPct by remember { mutableStateOf<Int?>(null) }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var showSplitDialog by remember { mutableStateOf(false) }
    var isSyncingSub by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showBootSplash by remember { mutableStateOf(true) }
    // Real smartphone→node latency (ms) measured from this phone's LTE/Wi-Fi, not a server guess
    var pingResults by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var isPinging by remember { mutableStateOf(false) }
    var lastPingAt by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        delay(1750)
        showBootSplash = false
    }

    // Rolling 32-second telemetry history for the live Canvas sparkline
    var rxHistory by remember { mutableStateOf(List(32) { 0L }) }
    var txHistory by remember { mutableStateOf(List(32) { 0L }) }

    LaunchedEffect(tunnelStats.uptimeSec, tunnelStats.state, tunnelStats.detail) {
        if (tunnelStats.state == "CONNECTED") {
            rxHistory = (rxHistory.drop(1) + tunnelStats.rxBps)
            txHistory = (txHistory.drop(1) + tunnelStats.txBps)
            statusBanner = null
        } else {
            rxHistory = List(32) { 0L }
            txHistory = List(32) { 0L }
            if (tunnelStats.state == "ERROR" && tunnelStats.detail.isNotBlank()) {
                statusBanner = "Ошибка VPN-туннеля: ${tunnelStats.detail}"
            }
        }
    }

    suspend fun syncSubscription(url: String, tok: String, switchToTunnelTab: Boolean = false) {
        if (tok.isBlank()) return
        if (tok.startsWith("astra://")) {
            prefs.subToken = tok
            prefs.lastAstraUri = tok
            statusBanner = "Прямой ключ AstraURI сохранён"
            if (switchToTunnelTab) currentTab = BottomTab.TUNNEL
            return
        }
        if (url.isBlank()) {
            statusBanner = "Укажите адрес сервера (например http://IP:8080)"
            return
        }
        isSyncingSub = true
        statusBanner = null
        repo.loadSubscription(url, tok, prefs.deviceId, prefs.deviceName)
            .onSuccess { loaded ->
                manifest = loaded
                prefs.controlPlaneUrl = url
                prefs.subToken = tok
                val savedId = prefs.selectedNodeId
                selectedNode = loaded.nodes.firstOrNull { it.id == savedId }
                    ?: loaded.nodes.firstOrNull { it.id == loaded.recommendedNodeId }
                    ?: loaded.nodes.firstOrNull()
                selectedNode?.let {
                    prefs.selectedNodeId = it.id
                    prefs.lastAstraUri = it.astraUri
                }
                // Cache the operator's support/renewal link so the buttons keep working offline
                if (loaded.supportUrl.isNotBlank()) prefs.supportTelegram = loaded.supportUrl
                else if (loaded.botRenewUrl.isNotBlank()) prefs.supportTelegram = loaded.botRenewUrl
                availableUpdate = InAppApkUpdater.checkUpdateAvailable(loaded.appUpdate, url)
                if (switchToTunnelTab) currentTab = BottomTab.TUNNEL
            }
            .onFailure { err ->
                statusBanner = "Ошибка подписки: ${err.message}"
            }
        isSyncingSub = false
    }

    // The cloud demo stand lives in GitHub Actions: its public URL changes on every restart.
    // If the saved control plane stops answering, look the new address up in the release manifest
    // and retry — the user never has to type the URL or reinstall the APK.
    suspend fun refreshDemoEndpointAndRetry(): Boolean {
        // Only the Lab build may talk to the public demo stand. A paying customer's app must
        // never silently switch itself to somebody else's demo server.
        if (BuildConfig.IS_COMMERCIAL) return false
        val found = repo.discoverLiveCloudDemo().getOrNull() ?: return false
        val (liveUrl, demoTok) = found
        if (liveUrl.isBlank() || demoTok.isBlank()) return false
        val ok = repo.loadSubscription(liveUrl, demoTok, prefs.deviceId, prefs.deviceName).isSuccess
        if (ok) {
            controlPlaneUrl = liveUrl
            subToken = demoTok
            prefs.controlPlaneUrl = liveUrl
            prefs.subToken = demoTok
        }
        return ok
    }

    // Load installed apps in background + auto-restore saved subscription or deep link on boot
    LaunchedEffect(Unit) {
        launch(Dispatchers.IO) {
            val apps = loadUserInstalledApps(context)
            withContext(Dispatchers.Main) { installedApps = apps }
        }
        if (subToken.isNotBlank()) {
            val reachable = runCatching {
                URL(controlPlaneUrl).openConnection().let { it as HttpURLConnection }
                    .apply { connectTimeout = 4000; readTimeout = 4000 }
                    .responseCode in 200..399
            }.getOrDefault(false)
            val healed = !reachable && initialDeepLink.isNullOrBlank() &&
                refreshDemoEndpointAndRetry()
            if (!healed) syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = false)
        } else {
            availableUpdate = InAppApkUpdater.checkUpdateAvailable(null, prefs.controlPlaneUrl)
        }
    }

    // Telegram bot 1-tap links (astravpn://connect?..., https://host/connect/sub_…),
    // admin QR codes (astra-sub://host/sub_...) and raw astra:// keys.
    LaunchedEffect(initialDeepLink) {
        val raw = initialDeepLink?.trim().orEmpty()
        if (raw.isBlank()) return@LaunchedEffect
        var host: String? = null
        var tok = raw
        parseDeepLinkOrToken(raw) { h, t -> host = h; tok = t }
        if (!host.isNullOrBlank()) controlPlaneUrl = host!!
        subToken = tok
        if (tok.startsWith("astra://")) {
            prefs.lastAstraUri = tok
            prefs.subToken = tok
            currentTab = BottomTab.TUNNEL
            statusBanner = "Ключ доступа активирован — нажмите «ПУСК»"
        } else if (tok.isNotBlank()) {
            syncSubscription(host ?: controlPlaneUrl, tok, switchToTunnelTab = true)
        }
    }

    // Measure true latency to every node whenever the subscription refreshes (and every 60 s)
    LaunchedEffect(manifest?.subscriptionToken, lastPingAt) {
        val nodes = manifest?.nodes.orEmpty()
        if (nodes.isEmpty()) return@LaunchedEffect
        isPinging = true
        val measured = NodeLatencyProbe.measureAll(nodes)
        if (measured.isNotEmpty()) pingResults = pingResults + measured
        isPinging = false
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val uri = selectedNode?.astraUri ?: subToken
            startVpnService(context, uri, transportMode, killSwitchEnabled, excludedApps)
        }
    }

    fun triggerConnectOrDisconnect() {
        if (tunnelStats.state == "CONNECTED" || tunnelStats.state == "CONNECTING") {
            val stop = Intent(context, AstraVpnService::class.java).apply {
                action = AstraVpnService.ACTION_DISCONNECT
            }
            runCatching { context.startService(stop) }
                .onFailure { err -> statusBanner = "Ошибка остановки сервиса: ${err.message}" }
        } else {
            val targetUri = selectedNode?.astraUri
                ?: prefs.lastAstraUri.takeIf { it.startsWith("astra://") }
                ?: if (subToken.startsWith("astra://")) subToken else null
            if (targetUri.isNullOrBlank()) {
                currentTab = BottomTab.PROFILE
                statusBanner = "Отсканируйте QR-код или активируйте подписку sub_..."
                return
            }
            statusBanner = null
            val prep = VpnService.prepare(context)
            if (prep != null) {
                vpnPermissionLauncher.launch(prep)
            } else {
                runCatching {
                    startVpnService(context, targetUri, transportMode, killSwitchEnabled, excludedApps)
                }.onFailure { err ->
                    statusBanner = "Не удалось запустить VPN-сервис: ${err.message}"
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = CyberBgTop,
            bottomBar = {
            CyberBottomNavBar(
                currentTab = currentTab,
                locationsCount = manifest?.nodes?.size ?: 0,
                hasSubscription = manifest != null || subToken.startsWith("astra://"),
                onSelectTab = { currentTab = it }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(CyberBgTop, CyberBgBottom)))
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp, vertical = 12.dp)
            ) {
                // Top Cyber Header Bar
                TopCyberHeader(
                    isConnected = tunnelStats.state == "CONNECTED",
                    isConnecting = tunnelStats.state == "CONNECTING",
                    activeProto = tunnelStats.transport.uppercase(),
                    countryLabel = selectedNode?.name.orEmpty(),
                    excludedCount = excludedApps.size,
                    onOpenSplitTunnel = { showSplitDialog = true }
                )

                // In-App Self-Updater Banner (when a newer APK release is available)
                availableUpdate?.let { upd ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x2806B6D4))
                            .border(1.dp, CyberCyan, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Доступна версия ${upd.latestVersionName}",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (updateProgressPct != null) "Скачивание APK: ${updateProgressPct}%..." else "Нажмите для автообновления в 1 касание",
                                color = CyberCyan,
                                fontSize = 11.sp
                            )
                        }
                        Button(
                            enabled = updateProgressPct == null,
                            onClick = {
                                updateProgressPct = 1
                                scope.launch {
                                    InAppApkUpdater.downloadAndInstallApk(context, upd.apkDownloadUrl) { pct ->
                                        updateProgressPct = pct
                                    }.onFailure { err ->
                                        statusBanner = "Ошибка автообновления: ${err.message}"
                                    }
                                    updateProgressPct = null
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = if (updateProgressPct != null) "${updateProgressPct}%" else "Обновить",
                                color = Color(0xFF041019),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }

                statusBanner?.let { msg ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x26F59E0B))
                            .border(1.dp, Color(0x55F59E0B), RoundedCornerShape(12.dp))
                            .clickable { statusBanner = null }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(msg, color = Color(0xFFFCD34D), fontSize = 12.sp)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                when (currentTab) {
                    BottomTab.TUNNEL -> TunnelDashboardTab(
                        tunnelStats = tunnelStats,
                        selectedNode = selectedNode,
                        manifest = manifest,
                        livePingMs = selectedNode?.let { pingResults[it.id] },
                        onOpenRenew = {
                            val link = manifest?.botRenewUrl.orEmpty().ifBlank { prefs.supportTelegram }
                            if (link.isBlank()) {
                                statusBanner = "Ссылка на продление не настроена — напишите в поддержку"
                            } else {
                                openExternalUrl(context, link)
                            }
                        },
                        onOpenSupport = {
                            val link = manifest?.supportUrl.orEmpty().ifBlank { prefs.supportTelegram }
                            if (link.isBlank()) {
                                statusBanner = "Поддержка: свяжитесь с продавцом подписки"
                            } else {
                                openExternalUrl(context, link)
                            }
                        },
                        transportMode = transportMode,
                        rxHistory = rxHistory,
                        txHistory = txHistory,
                        onTogglePower = ::triggerConnectOrDisconnect,
                        onChangeTransport = { mode ->
                            transportMode = mode
                            prefs.transportMode = mode
                            if (tunnelStats.state == "CONNECTED") {
                                val uri = selectedNode?.astraUri ?: subToken
                                startVpnService(context, uri, mode, killSwitchEnabled, excludedApps)
                            }
                        },
                        onOpenLocations = { currentTab = BottomTab.LOCATIONS }
                    )

                    BottomTab.LOCATIONS -> LocationsTab(
                        manifest = manifest,
                        selectedNode = selectedNode,
                        isSyncing = isSyncingSub,
                        pingResults = pingResults,
                        isPinging = isPinging,
                        onMeasurePing = { lastPingAt = System.currentTimeMillis() },
                        onRefresh = {
                            scope.launch { syncSubscription(controlPlaneUrl, subToken) }
                        },
                        onSelectNode = { node ->
                            selectedNode = node
                            prefs.selectedNodeId = node.id
                            prefs.lastAstraUri = node.astraUri
                            currentTab = BottomTab.TUNNEL
                            if (tunnelStats.state == "CONNECTED") {
                                startVpnService(context, node.astraUri, transportMode, killSwitchEnabled, excludedApps)
                            }
                        },
                        onGoToProfile = { currentTab = BottomTab.PROFILE }
                    )

                    BottomTab.PROFILE -> ProfileAndSettingsTab(
                        controlPlaneUrl = controlPlaneUrl,
                        subToken = subToken,
                        currentDeviceName = prefs.deviceName,
                        manifest = manifest,
                        killSwitchEnabled = killSwitchEnabled,
                        autoStartEnabled = autoStartOnBoot,
                        excludedAppsCount = excludedApps.size,
                        isSyncing = isSyncingSub,
                        onUrlChange = { controlPlaneUrl = it },
                        onTokenChange = { subToken = it },
                        onScanQr = {
                            scanSubscriptionQrCode(
                                context = context,
                                onResult = { scannedHost, tok ->
                                    if (scannedHost != null) controlPlaneUrl = scannedHost
                                    subToken = tok
                                    scope.launch {
                                        syncSubscription(
                                            scannedHost ?: controlPlaneUrl,
                                            tok,
                                            switchToTunnelTab = true
                                        )
                                    }
                                },
                                onError = { err -> statusBanner = err }
                            )
                        },
                        onActivateSub = {
                            scope.launch {
                                syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = true)
                            }
                        },
                        onActivateKey = { host, tok ->
                            val url = host ?: controlPlaneUrl
                            controlPlaneUrl = url
                            subToken = tok
                            scope.launch {
                                syncSubscription(url, tok, switchToTunnelTab = true)
                            }
                        },
                        onConnectLiveCloudDemo = {
                            scope.launch {
                                isSyncingSub = true
                                statusBanner = null
                                repo.discoverLiveCloudDemo()
                                    .onSuccess { (liveUrl, demoTok) ->
                                        controlPlaneUrl = liveUrl
                                        subToken = demoTok
                                        syncSubscription(liveUrl, demoTok, switchToTunnelTab = true)
                                    }
                                    .onFailure { err ->
                                        isSyncingSub = false
                                        statusBanner = err.message ?: "Облачный демо-сервер недоступен"
                                    }
                            }
                        },
                        onResetDevices = {
                            scope.launch {
                                isSyncingSub = true
                                repo.resetBoundDevices(controlPlaneUrl, subToken, prefs.deviceId, prefs.deviceName)
                                    .onSuccess { updated ->
                                        manifest = updated
                                        statusBanner = "Старые смартфоны отвязаны от подписки"
                                    }
                                    .onFailure { err -> statusBanner = "Ошибка сброса: ${err.message}" }
                                isSyncingSub = false
                            }
                        },
                        onToggleKillSwitch = { enabled ->
                            killSwitchEnabled = enabled
                            prefs.killSwitch = enabled
                        },
                        onToggleAutoStart = { enabled ->
                            autoStartOnBoot = enabled
                            prefs.autoStartOnBoot = enabled
                        },
                        onOpenSplitApps = { showSplitDialog = true }
                    )
                }
            }
        }
    }

    if (showSplitDialog) {
        SplitTunnelingDialog(
            installedApps = installedApps,
            excludedPackages = excludedApps,
            onApplyRuPreset = {
                val matched = RuPreset.match(installedApps.map { InstalledAppLite(it.packageName, it.label) })
                val updated = excludedApps + matched
                excludedApps = updated
                prefs.excludedApps = updated
                statusBanner = if (matched.isEmpty()) {
                    "Не найдено приложений РФ — отметьте банки вручную ниже"
                } else {
                    "Пресет РФ включён: ${matched.size} приложений идут напрямую мимо VPN"
                }
            },
            onTogglePackage = { pkg ->
                val updated = if (excludedApps.contains(pkg)) excludedApps - pkg else excludedApps + pkg
                excludedApps = updated
                prefs.excludedApps = updated
            },
            onDismiss = {
                showSplitDialog = false
                if (tunnelStats.state == "CONNECTED") {
                    val uri = selectedNode?.astraUri ?: subToken
                    startVpnService(context, uri, transportMode, killSwitchEnabled, excludedApps)
                }
            }
        )
    }

        AstraSplashOverlay(visible = showBootSplash)
    }
}

@Composable
private fun TopCyberHeader(
    isConnected: Boolean,
    isConnecting: Boolean,
    activeProto: String,
    countryLabel: String,
    excludedCount: Int,
    onOpenSplitTunnel: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f, fill = false)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(
                        Brush.linearGradient(
                            if (isConnected) listOf(CyberEmerald, CyberCyan)
                            else listOf(Color(0xFF1E3A8A), CyberCyan)
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text("⚡", fontSize = 18.sp)
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (BuildConfig.IS_COMMERCIAL) "AstraVPN" else "AstraVPN Lab",
                        color = Color.White,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (isConnected) Color(0x2810B981) else Color(0x2238BDF8))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (isConnected) activeProto.ifBlank { "VPN" } else "PRO",
                            color = if (isConnected) CyberEmeraldBright else CyberCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Text(
                    text = when {
                        isConnected && countryLabel.isNotBlank() ->
                            "Соединение защищено · $countryLabel"
                        isConnected -> "Соединение защищено"
                        isConnecting -> "Устанавливаем соединение…"
                        else -> "VPN выключен — трафик виден провайдеру"
                    },
                    color = if (isConnected) CyberEmeraldBright else CyberTextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Quick Split-Tunneling pill — short label + fixed width so «Исключения (N)» never wraps
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF101B33))
                .border(1.dp, CyberGlassBorder, RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenSplitTunnel)
                .padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            Text(
                text = "Исключения $excludedCount",
                color = CyberCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun TunnelDashboardTab(
    tunnelStats: TunnelRuntimeStats,
    selectedNode: VpnNodeItem?,
    manifest: SubscriptionManifest?,
    livePingMs: Int?,
    onOpenRenew: () -> Unit,
    onOpenSupport: () -> Unit,
    transportMode: String,
    rxHistory: List<Long>,
    txHistory: List<Long>,
    onTogglePower: () -> Unit,
    onChangeTransport: (String) -> Unit,
    onOpenLocations: () -> Unit
) {
    val isConnected = tunnelStats.state == "CONNECTED"
    val isConnecting = tunnelStats.state == "CONNECTING"
    val isError = tunnelStats.state == "ERROR"

    val expiresAt = manifest?.expiresAt.orEmpty()
    val hasExpiry = SubscriptionExpiry.parse(expiresAt) != null
    val expired = hasExpiry && SubscriptionExpiry.isExpired(expiresAt)
    val daysLeft = if (hasExpiry) SubscriptionExpiry.daysLeft(expiresAt) else null
    val expiringSoon = daysLeft != null && daysLeft >= 0L && daysLeft <= 5L

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Session Timer & Assigned Virtual IP Pill
        Text(
            text = formatDurationHms(tunnelStats.uptimeSec),
            color = if (isConnected) Color.White else Color(0xFF475569),
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = when {
                isConnected -> "Защищено · IP ${tunnelStats.detail}"
                isError -> "Ошибка соединения: ${tunnelStats.detail}"
                isConnecting -> "Подключаемся: ${tunnelStats.detail}"
                else -> "Нажмите сферу для защиты"
            },
            color = when {
                isConnected -> CyberEmeraldBright
                isError -> Color(0xFFFCA5A5)
                isConnecting -> CyberCyan
                else -> CyberTextMuted
            },
            fontSize = 12.sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Animated Cyber Power Orb
        CyberPowerOrb(
            isConnected = isConnected,
            isConnecting = isConnecting,
            transportLabel = when (transportMode) {
                "tls" -> "ОБХОД БЛОКИРОВОК"
                "udp" -> "БЫСТРЫЙ UDP"
                else -> "АВТО-РЕЖИМ"
            },
            onClick = onTogglePower
        )

        // Subscription lifecycle card (expiry / renew / support) — commercial customers only
        if (expired || expiringSoon) {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                highlightBorder = if (expired) Color(0x66F87171) else Color(0x66FBBF24)
            ) {
                Text(
                    text = if (expired) "Подписка истекла" else "Подписка скоро закончится",
                    color = if (expired) Color(0xFFFCA5A5) else Color(0xFFFCD34D),
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (expired) {
                        "Доступ к серверам приостановлен. Продлите подписку, чтобы снова включить VPN."
                    } else {
                        "${SubscriptionExpiry.humanLeft(expiresAt)} · до ${SubscriptionExpiry.humanDate(expiresAt)}"
                    },
                    color = CyberTextMuted,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onOpenRenew,
                        colors = ButtonDefaults.buttonColors(containerColor = CyberEmeraldBright),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "Продлить в Telegram",
                            color = Color(0xFF041019),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    OutlinedButton(onClick = onOpenSupport, modifier = Modifier.weight(1f)) {
                        Text(
                            "Поддержка",
                            color = CyberCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        // Selected Country Card (opens Locations tab on tap)
        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenLocations),
            highlightBorder = if (isConnected) Color(0x5534D399) else CyberGlassBorder
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Text(
                        text = countryCodeToFlag(selectedNode?.countryCode ?: "NL"),
                        fontSize = 28.sp
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedNode?.name ?: "Выбрать страну",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (selectedNode != null) {
                                val ping = livePingMs ?: selectedNode.latencyMs
                                "${ping} мс · Загрузка ${selectedNode.loadPercent}%"
                            } else {
                                "Нажмите, чтобы выбрать сервер"
                            },
                            color = CyberTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Text(
                    "Сменить ›",
                    color = CyberCyan,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Dual-Transport Segmented Selector
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF0A1122))
                .border(1.dp, Color(0x2294A3B8), RoundedCornerShape(14.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(
                "auto" to "⚡ Авто",
                "udp" to "🚀 Быстрый",
                "tls" to "🛡 Обход"
            ).forEach { (mode, label) ->
                val active = transportMode == mode
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (active) Brush.horizontalGradient(listOf(Color(0xFF0E7490), Color(0xFF0284C7)))
                            else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .clickable { onChangeTransport(mode) }
                        .padding(vertical = 9.dp)
                ) {
                    Text(
                        text = label,
                        color = if (active) Color.White else CyberTextMuted,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Live Speedometer + Real-Time Sparkline Graph Card
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("↓ СКАЧИВАНИЕ", color = CyberTextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text(
                        text = formatSpeedCompact(tunnelStats.rxBps),
                        color = CyberEmeraldBright,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text("Всего: ${formatBytesCompact(tunnelStats.rxBytes)}", color = CyberTextMuted, fontSize = 11.sp, maxLines = 1, softWrap = false)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("↑ ОТДАЧА", color = CyberTextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    Text(
                        text = formatSpeedCompact(tunnelStats.txBps),
                        color = CyberCyan,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text("Всего: ${formatBytesCompact(tunnelStats.txBytes)}", color = CyberTextMuted, fontSize = 11.sp, maxLines = 1, softWrap = false)
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            LiveTrafficSparkline(
                rxHistory = rxHistory,
                txHistory = txHistory,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            )
        }
    }
}

@Composable
private fun LocationsTab(
    manifest: SubscriptionManifest?,
    selectedNode: VpnNodeItem?,
    isSyncing: Boolean,
    pingResults: Map<String, Int>,
    isPinging: Boolean,
    onMeasurePing: () -> Unit,
    onRefresh: () -> Unit,
    onSelectNode: (VpnNodeItem) -> Unit,
    onGoToProfile: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Страны и серверы",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    "Выберите сервер — пинг измеряется с вашего телефона",
                    color = CyberTextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onMeasurePing, enabled = !isPinging) {
                    Text(
                        if (isPinging) "Замер…" else "Пинг",
                        color = CyberCyan,
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                TextButton(onClick = onRefresh, enabled = !isSyncing) {
                    Text(
                        if (isSyncing) "…" else "Обновить",
                        color = CyberCyan,
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        val nodes = manifest?.nodes.orEmpty()
        if (nodes.isEmpty()) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Text("Подписка ещё не подключена", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Перейдите в «Профиль», вставьте ключ доступа из Telegram-бота или отсканируйте QR-код.",
                    color = CyberTextMuted,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onGoToProfile,
                    colors = ButtonDefaults.buttonColors(containerColor = CyberCyan)
                ) {
                    Text("Подключить подписку", color = Color(0xFF041019), fontWeight = FontWeight.Bold)
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(nodes, key = { it.id }) { node ->
                    val isSelected = selectedNode?.id == node.id
                    val ping = pingResults[node.id] ?: node.latencyMs
                    val pingColor = when {
                        ping <= 45 -> CyberEmeraldBright
                        ping <= 100 -> CyberCyan
                        else -> Color(0xFFFBBF24)
                    }
                    GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectNode(node) },
                        highlightBorder = if (isSelected) CyberCyan else CyberGlassBorder
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Text(countryCodeToFlag(node.countryCode), fontSize = 30.sp)
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        node.name,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        if (node.region.isBlank()) "Загрузка ${node.loadPercent}%" else "${node.region} · Загрузка ${node.loadPercent}%",
                                        color = CyberTextMuted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    "$ping мс",
                                    color = pingColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (isSelected) {
                                    Text(
                                        "Выбран",
                                        color = CyberCyan,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileAndSettingsTab(
    controlPlaneUrl: String,
    subToken: String,
    currentDeviceName: String,
    manifest: SubscriptionManifest?,
    killSwitchEnabled: Boolean,
    autoStartEnabled: Boolean,
    excludedAppsCount: Int,
    isSyncing: Boolean,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onActivateSub: () -> Unit,
    onActivateKey: (String?, String) -> Unit,
    onConnectLiveCloudDemo: () -> Unit,
    onResetDevices: () -> Unit,
    onToggleKillSwitch: (Boolean) -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onOpenSplitApps: () -> Unit
) {
    val context = LocalContext.current
    var showAdvanced by remember { mutableStateOf(false) }
    var showLegal by remember { mutableStateOf(false) }

    val expiresAt = manifest?.expiresAt.orEmpty()
    val hasExpiry = SubscriptionExpiry.parse(expiresAt) != null
    val expired = hasExpiry && SubscriptionExpiry.isExpired(expiresAt)

    fun applyPastedKey(vararg sources: String?) {
        val raw = sources.firstNotNullOfOrNull { it?.trim()?.takeIf { v -> v.isNotBlank() } } ?: return
        var host: String? = null
        var tok = raw
        if (raw.startsWith("astravpn://", ignoreCase = true)) {
            val parsed = Uri.parse(raw)
            host = parsed.getQueryParameter("server") ?: parsed.getQueryParameter("host")
            tok = parsed.getQueryParameter("token") ?: parsed.getQueryParameter("key") ?: parsed.getQueryParameter("sub") ?: ""
        } else if (raw.startsWith("http://") || raw.startsWith("https://")) {
            // Support «https://vpn.example.com/sub_xxx» links straight from the bot
            runCatching {
                val uri = Uri.parse(raw)
                val segments = uri.pathSegments
                val tokenIdx = segments.indexOfLast { it.startsWith("sub_") || it.startsWith("astra") }
                if (tokenIdx >= 0 && segments.size > tokenIdx) {
                    tok = segments[tokenIdx]
                    host = uri.scheme + "://" + uri.host + (if (uri.port > 0) ":" + uri.port else "")
                }
            }
        } else {
            parseDeepLinkOrToken(raw) { h, t -> host = h; tok = t }
        }
        if (host != null) onUrlChange(host!!)
        onTokenChange(tok)
        if (tok.isNotBlank()) onActivateKey(host, tok)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Subscription Passport Card
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            highlightBorder = when {
                expired -> Color(0x66F87171)
                manifest?.allowed == true -> Color(0x6634D399)
                else -> CyberGlassBorder
            }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = manifest?.userName?.takeIf { it.isNotBlank() } ?: "Профиль не активирован",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (manifest != null) "Ваш IP в VPN: ${manifest.assignedIp}" else "Вставьте ключ доступа из бота",
                        color = CyberTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            when {
                                expired -> Color(0x28F87171)
                                manifest?.allowed == true -> Color(0x2810B981)
                                else -> Color(0x2294A3B8)
                            }
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = when {
                            expired -> "ИСТЕКЛА"
                            manifest?.allowed == true -> "АКТИВНА"
                            else -> "НЕ АКТИВНА"
                        },
                        color = when {
                            expired -> Color(0xFFFCA5A5)
                            manifest?.allowed == true -> CyberEmeraldBright
                            else -> CyberTextMuted
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            if (manifest != null) {
                Spacer(modifier = Modifier.height(12.dp))
                val quotaText = if (manifest.trafficLimitBytes > 0) {
                    "${formatBytesCompact(manifest.trafficUsedBytes)} из ${formatBytesCompact(manifest.trafficLimitBytes)}"
                } else {
                    "${formatBytesCompact(manifest.trafficUsedBytes)} · без ограничений"
                }
                Text(
                    "Трафик: $quotaText",
                    color = CyberCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false
                )
                if (hasExpiry) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${SubscriptionExpiry.humanLeft(expiresAt)} · до ${SubscriptionExpiry.humanDate(expiresAt)}",
                        color = if (expired) Color(0xFFFCA5A5) else if ((SubscriptionExpiry.daysLeft(expiresAt) ?: 99) <= 5) Color(0xFFFCD34D) else CyberTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Устройств: ${manifest.devicesUsed} из ${manifest.maxDevices}",
                        color = CyberTextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                    TextButton(
                        onClick = onResetDevices,
                        enabled = !isSyncing,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            "Отвязать чужие",
                            color = CyberCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        // One-field customer login: key from the bot, or QR, or manual server
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text("Вход по ключу доступа", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Ключ приходит от Telegram-бота вместе со ссылкой на подключение",
                color = CyberTextMuted,
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = subToken,
                onValueChange = onTokenChange,
                label = { Text("Ключ доступа или ссылка из бота", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { applyPastedKey(readClipboardText(context)) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text(
                        "📋 Вставить",
                        color = CyberCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                OutlinedButton(
                    onClick = onScanQr,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text(
                        "📷 QR-код",
                        color = CyberCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = onActivateSub,
                enabled = !isSyncing,
                colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isSyncing) "Проверяем ключ…" else "Активировать подписку",
                    color = Color(0xFF041019),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            TextButton(
                onClick = { showAdvanced = !showAdvanced },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (showAdvanced) "Скрыть ручной ввод" else "Указать сервер вручную",
                    color = CyberTextMuted,
                    fontSize = 11.sp
                )
            }
            if (showAdvanced) {
                OutlinedTextField(
                    value = controlPlaneUrl,
                    onValueChange = onUrlChange,
                    label = { Text("Адрес сервера (https://vpn.example.com)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Нужно только если бот не прислал ссылку автоматически.",
                    color = CyberTextMuted,
                    fontSize = 11.sp
                )
            }

            // Demo-only escape hatch — never rendered in the commercial (customer) build
            if (!BuildConfig.IS_COMMERCIAL) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onConnectLiveCloudDemo,
                    enabled = !isSyncing,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "🌐 Демо-режим (Живой Облачный VPN-Сервер)",
                        color = CyberEmeraldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Security & Split Tunneling Settings Card
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text("Защита и маршрутизация", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF111A2E))
                    .clickable(onClick = onOpenSplitApps)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Обход блокировок для банков",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        "Банки, Госуслуги, такси и маркетплейсы — напрямую, без отключения VPN",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                }
                Text(
                    "$excludedAppsCount прил. ›",
                    color = CyberCyan,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Kill Switch и автореконнект",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        "Защита от утечки IP и бесшовное переключение Wi-Fi ↔ LTE",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = killSwitchEnabled,
                    onCheckedChange = onToggleKillSwitch,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF050811),
                        checkedTrackColor = CyberEmeraldBright
                    )
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Автозапуск и плитка в шторке",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        "Поднимать VPN при включении телефона + кнопка в шторке Android",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = autoStartEnabled,
                    onCheckedChange = onToggleAutoStart,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF050811),
                        checkedTrackColor = CyberCyan
                    )
                )
            }
        }

        // Support / Renewal / Legal footer
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text("Помощь и документы", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { openExternalUrl(context, manifest?.supportUrl.orEmpty()) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("💬 Поддержка", color = CyberCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { openExternalUrl(context, manifest?.botRenewUrl.orEmpty()) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("🔄 Продлить", color = CyberEmeraldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            TextButton(
                onClick = { showLegal = true },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                Text(
                    "Политика конфиденциальности и публичная оферта",
                    color = CyberTextMuted,
                    fontSize = 11.sp
                )
            }
            Text(
                "Устройство: $currentDeviceName",
                color = Color(0xFF475569),
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    if (showLegal) {
        LegalDialog(
            privacyUrl = manifest?.privacyUrl.orEmpty(),
            onDismiss = { showLegal = false }
        )
    }
}

@Composable
private fun LegalDialog(privacyUrl: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0B1222),
        title = { Text("Документы сервиса", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "AstraVPN не сохраняет историю посещений, содержимое трафика и не передаёт данные третьим лицам. " +
                        "Для работы сервиса обрабатываются только технические данные: ключ подписки, модель устройства " +
                        "и объём переданного трафика.",
                    color = CyberTextMuted,
                    fontSize = 12.sp
                )
                Text(
                    "Оплачивая подписку, вы соглашаетесь с условиями публичной оферты: услуга оказывается до конца " +
                        "оплаченного периода, возврат возможен в течение 24 часов, если сервис не работал.",
                    color = CyberTextMuted,
                    fontSize = 12.sp
                )
                if (privacyUrl.isNotBlank()) {
                    TextButton(onClick = { openExternalUrl(context, privacyUrl) }) {
                        Text("Открыть полный текст на сайте", color = CyberCyan, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Понятно", color = CyberCyan) }
        }
    )
}

@Composable
private fun CyberBottomNavBar(
    currentTab: BottomTab,
    locationsCount: Int,
    hasSubscription: Boolean,
    onSelectTab: (BottomTab) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xF2070C1A))
            .border(width = 1.dp, color = Color(0x1F38BDF8))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        BottomTab.entries.forEach { tab ->
            val selected = currentTab == tab
            val subtitle = when (tab) {
                BottomTab.TUNNEL -> tab.title
                BottomTab.LOCATIONS -> if (locationsCount > 0) "${tab.title} · $locationsCount" else tab.title
                BottomTab.PROFILE -> if (hasSubscription) "${tab.title} ✓" else tab.title
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (selected) Color(0x2422D3EE) else Color.Transparent)
                    .clickable { onSelectTab(tab) }
                    .padding(vertical = 7.dp)
            ) {
                Text(tab.badgeGlyph, fontSize = 16.sp)
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = if (selected) CyberCyan else CyberTextMuted,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

private fun startVpnService(
    context: Context,
    astraUri: String,
    transportMode: String,
    killSwitch: Boolean,
    excludedApps: Set<String>
) {
    val intent = Intent(context, AstraVpnService::class.java).apply {
        action = AstraVpnService.ACTION_CONNECT
        putExtra(AstraVpnService.EXTRA_ASTRA_URI, astraUri)
        putExtra(AstraVpnService.EXTRA_TRANSPORT_MODE, transportMode)
        putExtra(AstraVpnService.EXTRA_KILL_SWITCH, killSwitch)
        putStringArrayListExtra(AstraVpnService.EXTRA_SPLIT_APPS, ArrayList(excludedApps))
    }
    context.startForegroundService(intent)
}
