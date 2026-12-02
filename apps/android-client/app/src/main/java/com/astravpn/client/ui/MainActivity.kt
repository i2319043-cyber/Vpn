package com.astravpn.client.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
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
import com.astravpn.client.data.AppUpdateMetadata
import com.astravpn.client.data.ClientPreferences
import com.astravpn.client.data.InAppApkUpdater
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deepLinkUri = intent?.data?.toString()
        setContent {
            val cyberScheme = darkColorScheme(
                primary = CyberCyan,
                secondary = CyberEmeraldBright,
                background = CyberBgTop,
                surface = Color(0xFF0D162B)
            )
            MaterialTheme(colorScheme = cyberScheme) {
                AstraVpnFlagshipApp(initialDeepLink = deepLinkUri)
            }
        }
    }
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
                availableUpdate = InAppApkUpdater.checkUpdateAvailable(loaded.appUpdate)
                if (switchToTunnelTab) currentTab = BottomTab.TUNNEL
            }
            .onFailure { err ->
                statusBanner = "Ошибка подписки: ${err.message}"
            }
        isSyncingSub = false
    }

    // Load installed apps in background + auto-restore saved subscription or deep link on boot
    LaunchedEffect(Unit) {
        launch(Dispatchers.IO) {
            val apps = loadUserInstalledApps(context)
            withContext(Dispatchers.Main) { installedApps = apps }
        }
        if (!initialDeepLink.isNullOrBlank()) {
            parseDeepLinkOrToken(initialDeepLink) { host, tok ->
                if (host != null) controlPlaneUrl = host
                subToken = tok
            }
        }
        if (subToken.isNotBlank()) {
            syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = false)
        } else {
            availableUpdate = InAppApkUpdater.checkUpdateAvailable(null)
        }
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
                    activeProto = tunnelStats.transport.uppercase(),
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
    activeProto: String,
    excludedCount: Int,
    onOpenSplitTunnel: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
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
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AstraVPN", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (isConnected) Color(0x2810B981) else Color(0x2238BDF8))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (isConnected) activeProto.ifBlank { "ONLINE" } else "PRO v2",
                            color = if (isConnected) CyberEmeraldBright else CyberCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Text(
                    text = if (isConnected) "Шифрование X25519 + AES-256-GCM активно" else "Защита трафика отключена",
                    color = if (isConnected) CyberEmeraldBright else CyberTextMuted,
                    fontSize = 11.sp
                )
            }
        }

        // Quick Split-Tunneling pill
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF101B33))
                .border(1.dp, CyberGlassBorder, RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenSplitTunnel)
                .padding(horizontal = 11.dp, vertical = 7.dp)
        ) {
            Text(
                text = "Банки ($excludedCount)",
                color = CyberCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun TunnelDashboardTab(
    tunnelStats: TunnelRuntimeStats,
    selectedNode: VpnNodeItem?,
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
                isConnected -> "VIP · ${tunnelStats.detail}"
                isError -> "Ошибка туннеля: ${tunnelStats.detail}"
                isConnecting -> "Установка шифрованного канала: ${tunnelStats.detail}"
                else -> "Нажмите сферу для мгновенной защиты"
            },
            color = when {
                isConnected -> CyberEmeraldBright
                isError -> Color(0xFFFCA5A5)
                isConnecting -> CyberCyan
                else -> CyberTextMuted
            },
            fontSize = 12.sp
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Animated Cyber Power Orb
        CyberPowerOrb(
            isConnected = isConnected,
            isConnecting = isConnecting,
            transportLabel = when (transportMode) {
                "tls" -> "TLS 1.3 STEALTH"
                "udp" -> "UDP TURBO"
                else -> "AUTO DUAL-CORE"
            },
            onClick = onTogglePower
        )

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
                    Column {
                        Text(
                            text = selectedNode?.name ?: "Выбрать страну / локацию",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (selectedNode != null) {
                                "${selectedNode.region} · Нагрузка ${selectedNode.loadPercent}% · ${selectedNode.latencyMs} ms"
                            } else {
                                "Нажмите, чтобы выбрать зарубежный узел"
                            },
                            color = CyberTextMuted,
                            fontSize = 12.sp
                        )
                    }
                }
                Text("Сменить ›", color = CyberCyan, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
                "auto" to "⚡ Auto (UDP+TLS)",
                "udp" to "🚀 UDP Direct",
                "tls" to "🛡 TLS 443"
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
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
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
                    Text("↓ СКАЧИВАНИЕ", color = CyberTextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = formatSpeedCompact(tunnelStats.rxBps),
                        color = CyberEmeraldBright,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text("Всего: ${formatBytesCompact(tunnelStats.rxBytes)}", color = CyberTextMuted, fontSize = 11.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("↑ ОТДАЧА", color = CyberTextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = formatSpeedCompact(tunnelStats.txBps),
                        color = CyberCyan,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text("Всего: ${formatBytesCompact(tunnelStats.txBytes)}", color = CyberTextMuted, fontSize = 11.sp)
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
            Column {
                Text("Серверы и Страны", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("Выберите оптимальную локацию для подключения", color = CyberTextMuted, fontSize = 12.sp)
            }
            TextButton(onClick = onRefresh, enabled = !isSyncing) {
                Text(if (isSyncing) "..." else "Обновить", color = CyberCyan)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        val nodes = manifest?.nodes.orEmpty()
        if (nodes.isEmpty()) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Text("Подписка ещё не подключена", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Перейдите во вкладку «Профиль», отсканируйте QR-код из Админ-панели или вставьте ваш код sub_...",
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
                    val pingColor = when {
                        node.latencyMs <= 45 -> CyberEmeraldBright
                        node.latencyMs <= 100 -> CyberCyan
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
                                Column {
                                    Text(node.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    Text(
                                        "${node.region} · Загрузка узла ${node.loadPercent}%",
                                        color = CyberTextMuted,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    "${node.latencyMs} ms",
                                    color = pingColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                                if (isSelected) {
                                    Text("Выбран ✓", color = CyberCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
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
    onConnectLiveCloudDemo: () -> Unit,
    onResetDevices: () -> Unit,
    onToggleKillSwitch: (Boolean) -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onOpenSplitApps: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Subscription Passport Card
        GlassCard(
            modifier = Modifier.fillMaxWidth(),
            highlightBorder = if (manifest?.allowed == true) Color(0x6634D399) else CyberGlassBorder
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = manifest?.userName ?: "Профиль не активирован",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (manifest != null) "Туннельный IP: ${manifest.assignedIp}" else "Подключите ключ по QR или коду",
                        color = CyberTextMuted,
                        fontSize = 12.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (manifest?.allowed == true) Color(0x2810B981) else Color(0x2294A3B8))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (manifest?.allowed == true) "АКТИВЕН" else "ОЖИДАНИЕ",
                        color = if (manifest?.allowed == true) CyberEmeraldBright else CyberTextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }

            if (manifest != null) {
                Spacer(modifier = Modifier.height(12.dp))
                val quotaText = if (manifest.trafficLimitBytes > 0) {
                    "${formatBytesCompact(manifest.trafficUsedBytes)} из ${formatBytesCompact(manifest.trafficLimitBytes)}"
                } else {
                    "${formatBytesCompact(manifest.trafficUsedBytes)} · Безлимитный тариф"
                }
                Text("Трафик по подписке: $quotaText", color = CyberCyan, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Устройств: ${manifest.devicesUsed} из ${manifest.maxDevices} ($currentDeviceName)",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                    TextButton(
                        onClick = onResetDevices,
                        enabled = !isSyncing,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("Отвязать чужие", color = CyberCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // QR & Key Activation Card
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text("Ключ подписки и Сервер", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = controlPlaneUrl,
                onValueChange = onUrlChange,
                label = { Text("Адрес сервера (http://IP:8080 или https://домен)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = subToken,
                onValueChange = onTokenChange,
                label = { Text("Код подписки sub_... или astra://") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onScanQr,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("📷 Сканировать QR", color = CyberCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = onActivateSub,
                    enabled = !isSyncing,
                    colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (isSyncing) "Загрузка..." else "Сохранить и Войти",
                        color = Color(0xFF041019),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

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
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }

        // Security & Split Tunneling Settings Card
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Text("Защита и Маршрутизация", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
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
                    Text("Раздельное туннелирование", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Банки, такси и Госуслуги работают напрямую без выключения VPN",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                }
                Text(
                    "$excludedAppsCount прил. ›",
                    color = CyberCyan,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Kill Switch + Автореконнект", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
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
                    Text("Автозапуск и Плитка в шторке", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Поднимать VPN при включении смартфона + кнопка AstraVPN в шторке Android",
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
    }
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
                BottomTab.LOCATIONS -> if (locationsCount > 0) "${tab.title} ($locationsCount)" else tab.title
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
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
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
