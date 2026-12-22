package com.astravpn.client.ui

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.text.format.DateFormat
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.client.BuildConfig
import com.astravpn.client.data.AppUpdateMetadata
import com.astravpn.client.data.ClientPreferences
import com.astravpn.client.data.GitHubClientIdRejected
import com.astravpn.client.data.DiagnosticLog
import com.astravpn.client.data.GithubDemoLauncher
import com.astravpn.client.data.InAppApkUpdater
import com.astravpn.client.data.InstalledAppLite
import com.astravpn.client.data.LiveDemoEndpoint
import com.astravpn.client.data.RuPreset
import com.astravpn.client.data.SubscriptionExpiry
import com.astravpn.client.data.SubscriptionHttpException
import com.astravpn.client.data.SubscriptionManifest
import com.astravpn.client.data.SubscriptionRepository
import com.astravpn.client.data.NetworkRestoreRetryGate
import com.astravpn.client.data.SubscriptionSyncGate
import com.astravpn.client.data.SubscriptionSyncRetryPolicy
import com.astravpn.client.data.isTransientNetworkFailure
import com.astravpn.client.data.subscriptionSuccessBanner
import com.astravpn.client.data.VpnNodeItem
import com.astravpn.client.vpn.AstraVpnService
import com.astravpn.client.vpn.TunnelRuntimeStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL

class MainActivity : ComponentActivity() {

    private val incomingDeepLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        incomingDeepLink.value = intent?.data?.toString()
        requestNotificationPermissionIfNeeded()
        setContent {
            // Keep Material surfaces deep and neutral; opaque app panels provide clear text contrast.
            val cyberScheme = darkColorScheme(
                primary = CyberCyan,
                secondary = CyberEmeraldBright,
                background = CyberBgTop,
                surface = Color(0xFF0A1220),
                surfaceVariant = Color(0xFF111C31),
                onSurfaceVariant = CyberTextMuted,
                outline = Color(0xFF243550),
                outlineVariant = Color(0xFF16233A),
                error = CyberRed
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

private fun networkDiagnosticsText(context: Context): String {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return "состояние сети недоступно"
    val network = manager.activeNetwork ?: return "сеть не подключена"
    val capabilities = manager.getNetworkCapabilities(network) ?: return "нет ответа от сети"
    if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
        return "сеть подключена без доступа к интернету"
    }
    return if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
        "интернет доступен"
    } else {
        "сеть есть, доступ в интернет не подтверждён"
    }
}

private fun probeHttpStatus(url: String): Int {
    if (url.isBlank()) return -1
    var connection: HttpURLConnection? = null
    return try {
        val opened = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 4_000
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        connection = opened
        opened.responseCode
    } catch (_: Exception) {
        -1
    } finally {
        connection?.disconnect()
    }
}

internal enum class ServiceCheckState {
    UNKNOWN, CHECKING, AVAILABLE, PROBLEM, ACTION_REQUIRED, NOT_APPLICABLE
}

internal data class ServiceCheckStatus(
    val state: ServiceCheckState = ServiceCheckState.UNKNOWN,
    val message: String = "Проверка ещё не запускалась",
    val checkedAtMillis: Long = 0L
)

private fun hasInternetNetwork(context: Context): Boolean {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    // Allow bounded attempts as soon as Android exposes an Internet-capable default network;
    // validation may still be in progress while a mobile carrier route is recovering.
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

private fun Throwable.isTransientSubscriptionFailure(): Boolean =
    SubscriptionSyncRetryPolicy.isTransientFailure(
        networkFailure = isTransientNetworkFailure(),
        httpStatus = (this as? SubscriptionHttpException)?.statusCode
    )

private fun friendlySubscriptionAccessMessage(manifest: SubscriptionManifest): String {
    val reason = manifest.blockReason.lowercase()
    return when {
        SubscriptionExpiry.isExpired(manifest.expiresAt) || reason.contains("expired") ->
            "Подписка истекла или приостановлена. Проверьте срок действия и обратитесь к продавцу для продления."
        reason.contains("device") || reason.contains("limit") ->
            "Достигнут лимит устройств. Отвяжите старое устройство или обратитесь в поддержку."
        else -> "Сервер ответил, но доступ по подписке приостановлен. Проверьте срок действия и обратитесь в поддержку."
    }
}

private fun friendlySubscriptionError(error: Throwable): String {
    if (error is SubscriptionHttpException) {
        return when (error.statusCode) {
            401, 403 -> "Сервер ответил, но доступ по ключу отклонён. Проверьте срок подписки и лимит устройств или обратитесь в поддержку."
            404 -> "Сервер ответил, но не нашёл подписку. Проверьте ключ и адрес сервера; если ключ верный, обратитесь в поддержку."
            408 -> "Истекло время ожидания ответа сервера управления. Попробуйте снова; состояние VPN-туннеля проверяется отдельно."
            429 -> "Сервер получил слишком много запросов. Подождите минуту и нажмите «Проверить снова»."
            in 500..599 -> "Сервер управления вернул временную ошибку. Приложение попробует снова; если ошибка сохранится, повторите позже."
            else -> "Сервер ответил, но подписку не удалось обновить. Проверьте ключ и обратитесь в поддержку, если ошибка повторится."
        }
    }
    if (error.isTransientNetworkFailure()) {
        val root = generateSequence(error) { it.cause }.take(8).firstOrNull { cause ->
            cause is UnknownHostException || cause is SocketTimeoutException
        }
        return when (root) {
            is UnknownHostException ->
                "Не удалось определить адрес сервера управления. Проверьте адрес и мобильную сеть; состояние VPN-туннеля отображается отдельно."
            is SocketTimeoutException ->
                "Истекло время ожидания ответа сервера управления. Возможны задержка или сбой маршрута; точная причина не определена. VPN-туннель проверяется отдельно."
            else ->
                "Не удалось связаться с сервером управления из-за сетевой ошибки. Проверьте мобильное соединение; состояние VPN-туннеля отображается отдельно."
        }
    } else {
        return "Не удалось обновить данные подписки. Проверьте ключ и адрес сервера; если ошибка повторится, отправьте журнал диагностики."
    }
}

private enum class BottomTab(val title: String, val icon: AstraIconKind) {
    TUNNEL("Туннель", AstraIconKind.BOLT),
    LOCATIONS("Локации", AstraIconKind.GLOBE),
    PROFILE("Профиль", AstraIconKind.SHIELD)
}

@Composable
fun AstraVpnFlagshipApp(initialDeepLink: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ClientPreferences(context) }
    val repo = remember { SubscriptionRepository(context.applicationContext) }
    val githubLauncher = remember { GithubDemoLauncher(context) }
    var githubLaunchJob by remember { mutableStateOf<Job?>(null) }
    var githubSetup by remember { mutableStateOf(false) }
    var githubClientId by remember { mutableStateOf(githubLauncher.clientId) }
    var githubUserCode by remember { mutableStateOf<String?>(null) }
    val tunnelStats by AstraVpnService.runtimeState.collectAsState()

    var currentTab by remember { mutableStateOf(BottomTab.TUNNEL) }
    var labServer by remember { mutableStateOf(if (BuildConfig.IS_COMMERCIAL) "main" else prefs.initLabServer()) }
    // SharedPreferences is the single source of truth: every edit is written through
    // immediately (the previous build only updated in-memory state, so a restart or a
    // successful sync silently reverted the server address / access key the user typed).
    var controlPlaneUrl by remember { mutableStateOf(prefs.controlPlaneUrl) }
    var subToken by remember { mutableStateOf(prefs.subToken) }
    var subscriptionSyncInFlight by remember { mutableStateOf(false) }
    val subscriptionSyncGate = remember { SubscriptionSyncGate() }
    var retrySubscriptionAfterNetworkRestore by remember { mutableStateOf(false) }
    var controlPlaneCheck by remember {
        mutableStateOf(
            if (controlPlaneUrl.isBlank()) {
                ServiceCheckStatus(ServiceCheckState.ACTION_REQUIRED, "Укажите адрес сервера управления", 0L)
            } else {
                ServiceCheckStatus()
            }
        )
    }
    var subscriptionCheck by remember {
        mutableStateOf(
            when {
                subToken.isBlank() -> ServiceCheckStatus(
                    ServiceCheckState.ACTION_REQUIRED,
                    "Добавьте ключ подписки для проверки",
                    0L
                )
                subToken.startsWith("astra://") -> ServiceCheckStatus(
                    ServiceCheckState.NOT_APPLICABLE,
                    "Прямой ключ не проверяется через панель",
                    0L
                )
                else -> ServiceCheckStatus()
            }
        )
    }
    var locationCheck by remember { mutableStateOf(ServiceCheckStatus()) }
    var favoriteNodeIds by remember { mutableStateOf(prefs.favoriteNodeIds) }
    var diceAnimationEnabled by remember { mutableStateOf(prefs.diceAnimationEnabled) }

    fun updateControlPlaneUrl(value: String) {
        if (value != controlPlaneUrl) {
            retrySubscriptionAfterNetworkRestore = false
            controlPlaneCheck = if (value.isBlank()) {
                ServiceCheckStatus(ServiceCheckState.ACTION_REQUIRED, "Укажите адрес сервера управления", 0L)
            } else {
                ServiceCheckStatus(ServiceCheckState.UNKNOWN, "Адрес изменён — нажмите «Проверить снова»", 0L)
            }
            if (subToken.isNotBlank() && !subToken.startsWith("astra://")) {
                subscriptionCheck = ServiceCheckStatus(
                    ServiceCheckState.UNKNOWN,
                    "Адрес изменён — проверьте подписку снова",
                    0L
                )
            }
        }
        controlPlaneUrl = value
        prefs.controlPlaneUrl = value
    }

    fun updateSubToken(value: String) {
        if (value != subToken) {
            retrySubscriptionAfterNetworkRestore = false
            subscriptionCheck = when {
                value.isBlank() -> ServiceCheckStatus(
                    ServiceCheckState.ACTION_REQUIRED,
                    "Добавьте ключ подписки для проверки",
                    0L
                )
                value.startsWith("astra://") -> ServiceCheckStatus(
                    ServiceCheckState.NOT_APPLICABLE,
                    "Прямой ключ не проверяется через панель",
                    0L
                )
                else -> ServiceCheckStatus(
                    ServiceCheckState.UNKNOWN,
                    "Ключ изменён — нажмите «Проверить снова»",
                    0L
                )
            }
        }
        subToken = value
        prefs.subToken = value
    }

    // Leaving the Profile tab is an implicit "save" — users expect their edits to stick.
    LaunchedEffect(currentTab) {
        if (currentTab != BottomTab.PROFILE) {
            if (prefs.controlPlaneUrl != controlPlaneUrl) prefs.controlPlaneUrl = controlPlaneUrl
            if (prefs.subToken != subToken) prefs.subToken = subToken
        }
    }
    var transportMode by remember { mutableStateOf(prefs.transportMode) }
    var killSwitchEnabled by remember { mutableStateOf(prefs.killSwitch) }
    var autoStartOnBoot by remember { mutableStateOf(prefs.autoStartOnBoot) }
    var excludedApps by remember { mutableStateOf(prefs.excludedApps) }
    var splitOnlySelected by remember { mutableStateOf(prefs.splitOnlySelected) }
    var allowedApps by remember { mutableStateOf(prefs.allowedApps) }

    // Whatever list the tunnel should use right now, given the active split policy.
    fun activeSplitApps(): Set<String> = if (splitOnlySelected) allowedApps else excludedApps

    fun toggleFavoriteNode(nodeId: String) {
        favoriteNodeIds = favoriteNodeIds.toMutableSet().apply {
            if (!add(nodeId)) remove(nodeId)
        }
        prefs.favoriteNodeIds = favoriteNodeIds
    }

    var manifest by remember { mutableStateOf<SubscriptionManifest?>(null) }
    var selectedNode by remember { mutableStateOf<VpnNodeItem?>(null) }
    var availableUpdate by remember { mutableStateOf<AppUpdateMetadata?>(null) }
    var updateProgressPct by remember { mutableStateOf<Int?>(null) }
    var updateCheckStatus by remember {
        mutableStateOf(if (BuildConfig.IS_COMMERCIAL && subToken.isBlank()) "Активируйте подписку для проверки" else "Проверка ещё не запускалась")
    }
    var connectionDiagnosticsRunning by remember { mutableStateOf(false) }
    var connectionDiagnosticsReport by remember { mutableStateOf("Состояние соединения ещё не проверялось.") }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var showSplitDialog by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showConnectionInfo by remember { mutableStateOf(false) }
    var showLegalGlobal by remember { mutableStateOf(false) }
    var isSyncingSub by remember { mutableStateOf(false) }
    var isWaitingForGithubServer by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showBootSplash by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        DiagnosticLog.record(
            context,
            "app.started",
            "version" to BuildConfig.VERSION_NAME,
            "version_code" to BuildConfig.VERSION_CODE,
            "android_sdk" to Build.VERSION.SDK_INT,
            "edition" to if (BuildConfig.IS_COMMERCIAL) "commercial" else "lab"
        )
        delay(1750)
        showBootSplash = false
    }

    // Plan + monthly quota survive an offline restart through the preference cache,
    // so the tariff badge never flickers to empty while the control plane is unreachable.
    val planName = manifest?.planName?.takeIf { it.isNotBlank() } ?: prefs.cachedPlanName
    val planIsTrial = if (manifest != null) manifest!!.planIsTrial else prefs.cachedPlanIsTrial
    val quotaUsedBytes = if (manifest != null) manifest!!.trafficUsedBytes else prefs.cachedTrafficUsedBytes
    val quotaLimitBytes = if (manifest != null) manifest!!.trafficLimitBytes else prefs.cachedTrafficLimitBytes
    val quotaResetAt = manifest?.trafficResetAt?.takeIf { it.isNotBlank() } ?: prefs.cachedTrafficResetAt

    // Rolling 32-second telemetry history for the live Canvas sparkline
    var rxHistory by remember { mutableStateOf(List(32) { 0L }) }
    var txHistory by remember { mutableStateOf(List(32) { 0L }) }

    LaunchedEffect(tunnelStats.uptimeSec, tunnelStats.state, tunnelStats.detail) {
        if (tunnelStats.state == "CONNECTED") {
            rxHistory = (rxHistory.drop(1) + tunnelStats.rxBps)
            txHistory = (txHistory.drop(1) + tunnelStats.txBps)
            if (statusBanner?.startsWith("VPN-туннель:") == true) statusBanner = null
        } else {
            rxHistory = List(32) { 0L }
            txHistory = List(32) { 0L }
            if (tunnelStats.state == "ERROR" && tunnelStats.detail.isNotBlank()) {
                statusBanner = "VPN-туннель: ${friendlyTunnelError(tunnelStats.detail)}"
            }
        }
    }

    suspend fun syncSubscription(url: String, tok: String, switchToTunnelTab: Boolean = false) {
        if (subscriptionSyncInFlight || connectionDiagnosticsRunning) {
            DiagnosticLog.record(context, "subscription.sync.skipped", "reason" to "request_already_running")
            return
        }
        retrySubscriptionAfterNetworkRestore = false
        if (tok.isBlank()) {
            subscriptionCheck = ServiceCheckStatus(
                ServiceCheckState.ACTION_REQUIRED,
                "Добавьте ключ подписки, чтобы проверить доступ",
                0L
            )
            DiagnosticLog.record(context, "subscription.sync.skipped", "reason" to "token_missing")
            return
        }
        DiagnosticLog.record(
            context,
            "subscription.sync.started",
            "host" to DiagnosticLog.host(url),
            "token_present" to true
        )
        if (tok.startsWith("astra://")) {
            DiagnosticLog.record(context, "subscription.sync.completed", "source" to "direct_astra_uri")
            prefs.subToken = tok
            prefs.lastAstraUri = tok
            controlPlaneCheck = ServiceCheckStatus(
                ServiceCheckState.NOT_APPLICABLE,
                "Для прямого ключа сервер управления не используется",
                0L
            )
            subscriptionCheck = ServiceCheckStatus(
                ServiceCheckState.NOT_APPLICABLE,
                "Прямой ключ сохранён; проверка панели не требуется",
                0L
            )
            updateCheckStatus = "Для проверки обновлений подключите ключ подписки к серверу"
            statusBanner = "Прямой ключ AstraURI сохранён"
            if (switchToTunnelTab) currentTab = BottomTab.TUNNEL
            return
        }
        if (url.isBlank()) {
            controlPlaneCheck = ServiceCheckStatus(
                ServiceCheckState.ACTION_REQUIRED,
                "Укажите адрес сервера управления в настройках",
                0L
            )
            subscriptionCheck = ServiceCheckStatus(
                ServiceCheckState.ACTION_REQUIRED,
                "Для проверки подписки сначала укажите сервер",
                0L
            )
            DiagnosticLog.record(context, "subscription.sync.failed", "reason" to "control_plane_url_missing")
            updateCheckStatus = "Укажите адрес сервера в настройках"
            statusBanner = "Укажите адрес сервера управления в Настройках, затем нажмите «Проверить снова»"
            return
        }

        if (!subscriptionSyncGate.tryStart()) {
            DiagnosticLog.record(context, "subscription.sync.skipped", "reason" to "request_already_running")
            return
        }
        subscriptionSyncInFlight = true
        isSyncingSub = true
        controlPlaneCheck = controlPlaneCheck.copy(
            state = ServiceCheckState.CHECKING,
            message = "Проверяем ответ сервера управления…"
        )
        subscriptionCheck = subscriptionCheck.copy(
            state = ServiceCheckState.CHECKING,
            message = "Проверяем ключ и загружаем данные…"
        )
        var retriesUsed = 0
        try {
            var result = repo.loadSubscription(url, tok, prefs.deviceId, prefs.deviceName)
            while (
                result.isFailure &&
                SubscriptionSyncRetryPolicy.shouldRetry(
                    retriesUsed = retriesUsed,
                    isTransientFailure = result.exceptionOrNull()?.isTransientSubscriptionFailure() == true,
                    hasInternetNetwork = hasInternetNetwork(context)
                )
            ) {
                val retryNumber = retriesUsed + 1
                DiagnosticLog.record(
                    context,
                    "subscription.sync.retry_scheduled",
                    "host" to DiagnosticLog.host(url),
                    "retry_attempt" to retryNumber,
                    "max_retries" to SubscriptionSyncRetryPolicy.MAX_AUTO_RETRIES
                )
                statusBanner = "Сервер пока не ответил. Повторная проверка $retryNumber из ${SubscriptionSyncRetryPolicy.MAX_AUTO_RETRIES}…"
                delay(SubscriptionSyncRetryPolicy.delayBeforeRetry(retryNumber))
                if (url != controlPlaneUrl || tok != subToken) {
                    controlPlaneCheck = ServiceCheckStatus(
                        ServiceCheckState.UNKNOWN,
                        "Проверка остановлена: настройки сервера изменились",
                        0L
                    )
                    subscriptionCheck = ServiceCheckStatus(
                        ServiceCheckState.UNKNOWN,
                        "Проверка остановлена: ключ или сервер изменились",
                        0L
                    )
                    statusBanner = null
                    return
                }
                if (!hasInternetNetwork(context)) break
                result = repo.loadSubscription(url, tok, prefs.deviceId, prefs.deviceName)
                retriesUsed = retryNumber
            }

            result.onSuccess { loaded ->
                val checkedAt = System.currentTimeMillis()
                controlPlaneCheck = ServiceCheckStatus(
                    ServiceCheckState.AVAILABLE,
                    "Сервер ответил на запрос подписки",
                    checkedAt
                )
                subscriptionCheck = ServiceCheckStatus(
                    if (loaded.allowed) ServiceCheckState.AVAILABLE else ServiceCheckState.PROBLEM,
                    if (loaded.allowed) {
                        "Доступна · локаций ${loaded.nodes.size}"
                    } else {
                        friendlySubscriptionAccessMessage(loaded)
                    },
                    checkedAt
                )
                DiagnosticLog.record(
                    context,
                    "subscription.sync.completed",
                    "host" to DiagnosticLog.host(url),
                    "node_count" to loaded.nodes.size,
                    "subscription_allowed" to loaded.allowed,
                    "retry_count" to retriesUsed
                )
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
                updateCheckStatus = if (availableUpdate != null) {
                    "Доступна версия ${availableUpdate?.latestVersionName}"
                } else {
                    "Новых обновлений нет"
                }
                prefs.cachedPlanName = loaded.planName
                prefs.cachedPlanIsTrial = loaded.planIsTrial
                prefs.cachedTrafficUsedBytes = loaded.trafficUsedBytes
                prefs.cachedTrafficLimitBytes = loaded.trafficLimitBytes
                prefs.cachedTrafficResetAt = loaded.trafficResetAt
                // The per-install path can change with the server state. Always replace the
                // cached endpoint, including clearing it when the new manifest has none; an old
                // WSS route must never survive a server switch or a manifest refresh.
                prefs.cachedWsEndpoint = loaded.wsEndpoint
                // Keep the full manifest so the next cold start can render the server list
                // before the network answers (and even when it never does).
                repo.lastRawManifestJson.takeIf { it.isNotBlank() }?.let {
                    prefs.cachedManifestJson = it
                    prefs.lastSyncAtMillis = checkedAt
                }
                statusBanner = subscriptionSuccessBanner(
                    isAllowed = loaded.allowed,
                    accessMessage = friendlySubscriptionAccessMessage(loaded)
                )
                if (switchToTunnelTab) currentTab = BottomTab.TUNNEL
            }.onFailure { err ->
                val checkedAt = System.currentTimeMillis()
                retrySubscriptionAfterNetworkRestore = err.isTransientSubscriptionFailure()
                controlPlaneCheck = when {
                    err is SubscriptionHttpException && err.statusCode == 408 -> ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Истекло время ожидания ответа сервера управления",
                        checkedAt
                    )
                    err is SubscriptionHttpException && err.statusCode in 500..599 -> ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Сервер ответил с временной ошибкой",
                        checkedAt
                    )
                    err is SubscriptionHttpException -> ServiceCheckStatus(
                        ServiceCheckState.AVAILABLE,
                        "Сервер отвечает; проверьте данные подписки",
                        checkedAt
                    )
                    err.isTransientNetworkFailure() -> ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Нет ответа. Проверьте интернет и адрес сервера",
                        checkedAt
                    )
                    else -> ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Не удалось проверить ответ сервера. Повторите позже",
                        checkedAt
                    )
                }
                subscriptionCheck = ServiceCheckStatus(
                    ServiceCheckState.PROBLEM,
                    friendlySubscriptionError(err),
                    checkedAt
                )
                DiagnosticLog.record(
                    context,
                    "subscription.sync.failed",
                    "host" to DiagnosticLog.host(url),
                    "error_type" to err.javaClass.simpleName,
                    "http_status" to (err as? SubscriptionHttpException)?.statusCode,
                    "retry_count" to retriesUsed,
                    "network_retry_armed" to retrySubscriptionAfterNetworkRestore
                )
                statusBanner = friendlySubscriptionError(err)
                updateCheckStatus = "Не удалось обновить подписку. ${friendlySubscriptionError(err)}"
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val checkedAt = System.currentTimeMillis()
            retrySubscriptionAfterNetworkRestore = error.isTransientSubscriptionFailure()
            controlPlaneCheck = ServiceCheckStatus(
                ServiceCheckState.PROBLEM,
                if (retrySubscriptionAfterNetworkRestore) "Нет ответа. Проверьте интернет и адрес сервера" else "Проверка сервера не завершилась",
                checkedAt
            )
            subscriptionCheck = ServiceCheckStatus(
                ServiceCheckState.PROBLEM,
                friendlySubscriptionError(error),
                checkedAt
            )
            DiagnosticLog.record(
                context,
                "subscription.sync.failed",
                "host" to DiagnosticLog.host(url),
                "error_type" to error.javaClass.simpleName,
                "retry_count" to retriesUsed,
                "network_retry_armed" to retrySubscriptionAfterNetworkRestore
            )
            statusBanner = friendlySubscriptionError(error)
            updateCheckStatus = "Не удалось обновить подписку. ${friendlySubscriptionError(error)}"
        } finally {
            subscriptionSyncInFlight = false
            isSyncingSub = false
            subscriptionSyncGate.finish()
        }
    }

    // A one-off LTE route/TLS failure is not a bad subscription. syncSubscription makes a bounded
    // four-retry burst when Android exposes an Internet-capable default network; if that fails,
    // keep the cached manifest and retry on a restored route or at a quiet capped interval below.
    // Android does not let ordinary apps toggle mobile data or airplane mode themselves.
    DisposableEffect(retrySubscriptionAfterNetworkRestore, controlPlaneUrl, subToken) {
        if (!retrySubscriptionAfterNetworkRestore || subToken.isBlank() ||
            subToken.startsWith("astra://") || controlPlaneUrl.isBlank()
        ) {
            onDispose {}
        } else {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (manager == null) {
                onDispose {}
            } else {
                val networkAtFailure = manager.activeNetwork
                val initiallyValidated = networkAtFailure?.let {
                    manager.getNetworkCapabilities(it)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                } == true
                val retryGate = NetworkRestoreRetryGate(
                    networkAtFailure = networkAtFailure,
                    initiallyValidated = initiallyValidated
                )

                fun retryWhenReady(network: Network, capabilities: NetworkCapabilities) {
                    val isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    if (!retryGate.shouldScheduleRetry(network, hasInternet, isValidated)) return

                    scope.launch {
                        delay(1_000)
                        val activeNetwork = manager.activeNetwork
                        val activeCapabilities = activeNetwork?.let { manager.getNetworkCapabilities(it) }
                        if (activeCapabilities == null ||
                            !activeCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                            !activeCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        ) {
                            retryGate.resetScheduledRetry()
                            return@launch
                        }
                        if (!retrySubscriptionAfterNetworkRestore || subscriptionSyncInFlight || isSyncingSub ||
                            connectionDiagnosticsRunning || subToken.isBlank()
                        ) {
                            // Consume this network event rather than repeatedly retrying on every
                            // capabilities callback while another check is already running.
                            return@launch
                        }
                        val transport = when {
                            activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                            activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                            else -> "other"
                        }
                        DiagnosticLog.record(
                            context,
                            "subscription.sync.retry_after_network_restore",
                            "host" to DiagnosticLog.host(controlPlaneUrl),
                            "transport" to transport
                        )
                        syncSubscription(controlPlaneUrl, subToken)
                    }
                }

                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        manager.getNetworkCapabilities(network)?.let {
                            retryWhenReady(network, it)
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities
                    ) {
                        retryWhenReady(network, networkCapabilities)
                    }
                }
                val registration = runCatching { manager.registerDefaultNetworkCallback(callback) }
                registration.exceptionOrNull()?.let { error ->
                    DiagnosticLog.record(
                        context,
                        "subscription.sync.network_monitor_failed",
                        "error_type" to error.javaClass.simpleName
                    )
                }

                onDispose {
                    if (registration.isSuccess) {
                        runCatching { manager.unregisterNetworkCallback(callback) }
                    }
                }
            }
        }
    }

    // Network callbacks give an immediate retry when Android reports a restored route. Some
    // brief mobile-data stalls do not change Network/validation state, though, so keep a quiet
    // fallback while the screen is alive: 30s, 1m, 2m, then at most every 5m. A successful sync
    // clears the flag; changing the URL/key cancels this effect. The short burst above remains
    // strictly bounded, and these sparse retries avoid a rapid radio/API polling loop.
    LaunchedEffect(controlPlaneUrl, subToken) {
        var recoveryRound = 1
        while (true) {
            snapshotFlow { retrySubscriptionAfterNetworkRestore }.first { it }
            delay(SubscriptionSyncRetryPolicy.recoveryPollDelayMs(recoveryRound))
            if (!retrySubscriptionAfterNetworkRestore) {
                recoveryRound = 1
                continue
            }
            if (controlPlaneUrl.isNotBlank() && subToken.isNotBlank() &&
                !subToken.startsWith("astra://") && hasInternetNetwork(context) &&
                !subscriptionSyncInFlight && !isSyncingSub && !connectionDiagnosticsRunning
            ) {
                DiagnosticLog.record(
                    context,
                    "subscription.sync.recovery_poll",
                    "host" to DiagnosticLog.host(controlPlaneUrl),
                    "round" to recoveryRound
                )
                syncSubscription(controlPlaneUrl, subToken)
                recoveryRound++
            }
        }
    }

    fun startConnectionDiagnostics() {
        if (connectionDiagnosticsRunning || subscriptionSyncInFlight || isSyncingSub) return
        connectionDiagnosticsRunning = true
        connectionDiagnosticsReport = "Проверяем интернет, сервер управления, подписку и состояние VPN-туннеля…"
        controlPlaneCheck = controlPlaneCheck.copy(
            state = ServiceCheckState.CHECKING,
            message = "Проверяем доступность сервера…"
        )
        subscriptionCheck = when {
            subToken.isBlank() -> ServiceCheckStatus(
                ServiceCheckState.ACTION_REQUIRED,
                "Добавьте ключ подписки для проверки доступа",
                0L
            )
            subToken.startsWith("astra://") -> ServiceCheckStatus(
                ServiceCheckState.NOT_APPLICABLE,
                "Прямой ключ не проверяется через панель",
                0L
            )
            else -> subscriptionCheck.copy(
                state = ServiceCheckState.CHECKING,
                message = "Проверяем ключ и данные подписки…"
            )
        }
        if (selectedNode != null) {
            locationCheck = locationCheck.copy(
                state = ServiceCheckState.CHECKING,
                message = "Проверяем состояние VPN-туннеля и RTT…"
            )
        }
        scope.launch {
            try {
                val lines = mutableListOf<String>()
                val networkText = withContext(Dispatchers.IO) { networkDiagnosticsText(context) }
                val internetOk = networkText == "интернет доступен"
                lines += "Интернет: $networkText"

                val updateEndpoint = InAppApkUpdater.resolveSelfHostedUrl(
                    controlPlaneUrl,
                    "/api/client/v1/app-update"
                )
                var apiCode = -1
                var managementLine = "Сервер управления: не проверен"
                if (controlPlaneUrl.isBlank()) {
                    controlPlaneCheck = ServiceCheckStatus(
                        ServiceCheckState.ACTION_REQUIRED,
                        "Укажите адрес сервера управления в настройках",
                        0L
                    )
                    managementLine = "Сервер управления: укажите адрес в Настройках."
                } else {
                    apiCode = withContext(Dispatchers.IO) { probeHttpStatus(updateEndpoint) }
                    val checkedAt = System.currentTimeMillis()
                    controlPlaneCheck = when {
                        apiCode in 200..299 -> ServiceCheckStatus(
                            ServiceCheckState.AVAILABLE,
                            "Сервер управления отвечает",
                            checkedAt
                        )
                        apiCode in 300..499 -> ServiceCheckStatus(
                            ServiceCheckState.AVAILABLE,
                            "Сервер ответил; проверьте настройки запроса",
                            checkedAt
                        )
                        apiCode >= 500 -> ServiceCheckStatus(
                            ServiceCheckState.PROBLEM,
                            "Сервер ответил с ошибкой. Повторите позже",
                            checkedAt
                        )
                        else -> ServiceCheckStatus(
                            ServiceCheckState.PROBLEM,
                            "Нет ответа. Проверьте интернет и адрес сервера",
                            checkedAt
                        )
                    }
                    managementLine = when {
                        apiCode in 200..299 -> "Сервер управления: отвечает."
                        apiCode in 300..499 -> "Сервер управления: ответил, но запрос проверки не прошёл."
                        apiCode >= 500 -> "Сервер управления: ответил с ошибкой; повторите проверку позже."
                        else -> "Сервер управления: нет ответа. Проверьте интернет и адрес сервера."
                    }
                }

                var checkedManifest: SubscriptionManifest? = null
                var subscriptionError: Throwable? = null
                var subscriptionLine = "Подписка: не проверена."
                when {
                    subToken.isBlank() -> {
                        subscriptionCheck = ServiceCheckStatus(
                            ServiceCheckState.ACTION_REQUIRED,
                            "Добавьте ключ подписки для проверки доступа",
                            0L
                        )
                        subscriptionLine = "Подписка: добавьте ключ из бота и нажмите «Проверить снова»."
                    }
                    subToken.startsWith("astra://") -> {
                        subscriptionCheck = ServiceCheckStatus(
                            ServiceCheckState.NOT_APPLICABLE,
                            "Прямой ключ; проверка панели не используется",
                            0L
                        )
                        subscriptionLine = "Подписка: используется прямой ключ; проверка панели пропущена."
                    }
                    controlPlaneUrl.isBlank() -> {
                        subscriptionCheck = ServiceCheckStatus(
                            ServiceCheckState.ACTION_REQUIRED,
                            "Сначала укажите адрес сервера управления",
                            0L
                        )
                        subscriptionLine = "Подписка: не проверена — укажите адрес сервера в Настройках."
                    }
                    else -> {
                        val result = repo.loadSubscription(
                            controlPlaneUrl,
                            subToken,
                            prefs.deviceId,
                            prefs.deviceName
                        )
                        checkedManifest = result.getOrNull()
                        subscriptionError = result.exceptionOrNull()
                        val checkedAt = System.currentTimeMillis()
                        if (checkedManifest?.allowed == true) {
                            subscriptionCheck = ServiceCheckStatus(
                                ServiceCheckState.AVAILABLE,
                                "Доступна · локаций ${checkedManifest?.nodes?.size ?: 0}",
                                checkedAt
                            )
                            controlPlaneCheck = ServiceCheckStatus(
                                ServiceCheckState.AVAILABLE,
                                "Сервер ответил на запрос подписки",
                                checkedAt
                            )
                            managementLine = "Сервер управления: ответил на запрос подписки."
                            subscriptionLine = "Подписка: доступна, локаций ${checkedManifest?.nodes?.size ?: 0}."
                        } else if (checkedManifest != null) {
                            subscriptionCheck = ServiceCheckStatus(
                                ServiceCheckState.PROBLEM,
                                friendlySubscriptionAccessMessage(checkedManifest!!),
                                checkedAt
                            )
                            if (apiCode < 0) {
                                controlPlaneCheck = ServiceCheckStatus(
                                    ServiceCheckState.AVAILABLE,
                                    "Сервер отвечает; доступ по подписке приостановлен",
                                    checkedAt
                                )
                                managementLine = "Сервер управления: ответил; доступ по подписке приостановлен."
                            }
                            subscriptionLine = "Подписка: ${friendlySubscriptionAccessMessage(checkedManifest!!)}"
                        } else {
                            val error = subscriptionError ?: IllegalStateException("Subscription check failed")
                            subscriptionCheck = ServiceCheckStatus(
                                ServiceCheckState.PROBLEM,
                                friendlySubscriptionError(error),
                                checkedAt
                            )
                            if (error is SubscriptionHttpException && apiCode < 0) {
                                controlPlaneCheck = if (error.statusCode in 500..599) {
                                    ServiceCheckStatus(
                                        ServiceCheckState.PROBLEM,
                                        "Сервер ответил с временной ошибкой",
                                        checkedAt
                                    )
                                } else {
                                    ServiceCheckStatus(
                                        ServiceCheckState.AVAILABLE,
                                        "Сервер отвечает; подписка требует проверки",
                                        checkedAt
                                    )
                                }
                                managementLine = "Сервер управления: ответил, но подписку не подтвердил."
                            } else if (error.isTransientNetworkFailure() && apiCode < 0) {
                                controlPlaneCheck = ServiceCheckStatus(
                                    ServiceCheckState.PROBLEM,
                                    "Нет ответа. Проверьте интернет и адрес сервера",
                                    checkedAt
                                )
                                managementLine = "Сервер управления: нет ответа. Проверьте интернет и адрес сервера."
                            }
                            subscriptionLine = "Подписка: ${friendlySubscriptionError(error)}"
                        }
                    }
                }
                lines += managementLine
                lines += subscriptionLine

                val selectedNodeId = selectedNode?.id ?: prefs.selectedNodeId
                val candidateNode = checkedManifest?.nodes?.firstOrNull { it.id == selectedNodeId } ?: selectedNode
                val tunnelConnected = tunnelStats.state.equals("CONNECTED", ignoreCase = true)
                val tunnelConnecting = tunnelStats.state.equals("CONNECTING", ignoreCase = true)
                var tunnelRttMs = 0
                if (candidateNode != null) {
                    val checkedAt = System.currentTimeMillis()
                    when {
                        tunnelConnected -> {
                            tunnelRttMs = tunnelStats.pingRttMs.coerceAtLeast(0)
                            if (tunnelRttMs > 0) {
                                locationCheck = ServiceCheckStatus(
                                    ServiceCheckState.AVAILABLE,
                                    "$tunnelRttMs мс · RTT зашифрованного VPN-туннеля",
                                    checkedAt
                                )
                                lines += "RTT VPN-туннеля до ${candidateNode.name}: $tunnelRttMs мс (измерен по ответу на зашифрованный keepalive)."
                            } else {
                                locationCheck = ServiceCheckStatus(
                                    ServiceCheckState.AVAILABLE,
                                    "VPN-туннель работает; ожидаем ответ для измерения RTT",
                                    checkedAt
                                )
                                lines += "VPN-туннель подключён к ${candidateNode.name}; измеренный RTT появится после ответа на служебный пакет."
                            }
                        }
                        tunnelConnecting -> {
                            locationCheck = ServiceCheckStatus(
                                ServiceCheckState.CHECKING,
                                "Измерим RTT после подключения туннеля",
                                checkedAt
                            )
                            lines += "Измерение RTT до ${candidateNode.name}: ожидаем подключения VPN-туннеля."
                        }
                        else -> {
                            locationCheck = ServiceCheckStatus(
                                ServiceCheckState.NOT_APPLICABLE,
                                "Независимый RTT до подключения недоступен",
                                checkedAt
                            )
                            lines += "Независимый замер задержки до ${candidateNode.name} недоступен до подключения; фактический RTT будет измерен по ответам VPN-туннеля."
                        }
                    }
                } else {
                    locationCheck = ServiceCheckStatus(
                        ServiceCheckState.ACTION_REQUIRED,
                        "Выберите локацию, чтобы показать её состояние",
                        0L
                    )
                    lines += "Состояние локации: выберите сервер на вкладке «Локации»."
                }

                lines += when (tunnelStats.state.uppercase()) {
                    "CONNECTED" -> if (tunnelStats.serverSilenceSec >= 25L) {
                        "VPN-туннель: подключён; давно нет ответа от VPN-сервера."
                    } else {
                        "VPN-туннель: подключён."
                    }
                    "CONNECTING" -> "VPN-туннель: выполняется подключение."
                    "ERROR" -> "VPN-туннель: ${friendlyTunnelError(tunnelStats.detail)}"
                    else -> "VPN-туннель: выключен."
                }

                val advice = when {
                    !internetOk && apiCode < 0 && checkedManifest == null && subscriptionError !is SubscriptionHttpException ->
                        "Совет: сеть ещё не подтверждена и сервер не ответил. Проверьте мобильную сеть или Wi‑Fi, затем нажмите «Проверить снова»."
                    controlPlaneCheck.state == ServiceCheckState.PROBLEM -> "Совет: проверьте адрес сервера управления и повторите проверку позже."
                    subToken.isBlank() -> "Совет: добавьте ключ доступа из Telegram-бота."
                    subscriptionCheck.state == ServiceCheckState.PROBLEM -> "Совет: проверьте ключ и срок подписки; при повторе отправьте журнал диагностики."
                    tunnelStats.state == "ERROR" -> "Совет: проверьте интернет и повторите подключение; при повторе отправьте журнал диагностики."
                    else -> "Проверка завершена. Статус туннеля, сервера управления, подписки и RTT показан отдельно."
                }
                lines += advice
                connectionDiagnosticsReport = lines.joinToString("\n")
                DiagnosticLog.record(
                    context,
                    "connection.diagnostics.completed",
                    "internet_ok" to internetOk,
                    "control_plane_responded" to (
                        apiCode > 0 || checkedManifest != null || subscriptionError is SubscriptionHttpException
                    ),
                    "control_plane_http_status" to apiCode.takeIf { it > 0 },
                    "subscription_ok" to (checkedManifest?.allowed == true),
                    "subscription_response_received" to (checkedManifest != null),
                    "subscription_allowed" to checkedManifest?.allowed,
                    "subscription_error_type" to subscriptionError?.javaClass?.simpleName,
                    "subscription_http_status" to (subscriptionError as? SubscriptionHttpException)?.statusCode,
                    "tunnel_connected" to tunnelConnected,
                    "tunnel_rtt_ms" to tunnelRttMs.takeIf { tunnelConnected && it > 0 },
                    "tunnel_rtt_available" to (tunnelConnected && tunnelRttMs > 0),
                    "preconnection_rtt_available" to false,
                    "tunnel_state" to tunnelStats.state
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val checkedAt = System.currentTimeMillis()
                connectionDiagnosticsReport = "Не удалось завершить проверку. Проверьте интернет и нажмите «Проверить снова»."
                if (controlPlaneCheck.state == ServiceCheckState.CHECKING) {
                    controlPlaneCheck = ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Не удалось проверить сервер. Повторите позже",
                        checkedAt
                    )
                }
                if (subscriptionCheck.state == ServiceCheckState.CHECKING) {
                    subscriptionCheck = ServiceCheckStatus(
                        ServiceCheckState.PROBLEM,
                        "Не удалось проверить подписку. Проверьте ключ и подключение",
                        checkedAt
                    )
                }
                if (locationCheck.state == ServiceCheckState.CHECKING) {
                    locationCheck = ServiceCheckStatus(
                        ServiceCheckState.NOT_APPLICABLE,
                        if (tunnelStats.state.equals("CONNECTED", ignoreCase = true)) {
                            "VPN-туннель подключён; RTT измеряется по ответам сервера"
                        } else {
                            "Независимое измерение RTT недоступно до подключения VPN"
                        },
                        checkedAt
                    )
                }
                DiagnosticLog.record(
                    context,
                    "connection.diagnostics.failed",
                    "error_type" to error.javaClass.simpleName
                )
            } finally {
                connectionDiagnosticsRunning = false
            }
        }
    }

    fun checkConnectionAgain() {
        startConnectionDiagnostics()
    }

    fun checkForUpdatesNow() {
        if (isSyncingSub || subscriptionSyncInFlight || connectionDiagnosticsRunning) return
        if (subToken.isNotBlank() && !subToken.startsWith("astra://")) {
            updateCheckStatus = "Проверяем версию на сервере…"
            scope.launch { syncSubscription(controlPlaneUrl, subToken) }
        } else if (!BuildConfig.IS_COMMERCIAL) {
            updateCheckStatus = "Проверяем GitHub Releases…"
            scope.launch {
                val found = InAppApkUpdater.checkUpdateAvailable(null, controlPlaneUrl)
                availableUpdate = found
                updateCheckStatus = if (found != null) {
                    "Доступна версия ${found.latestVersionName}"
                } else {
                    "Обновление не найдено или GitHub временно недоступен"
                }
            }
        } else {
            updateCheckStatus = "Активируйте подписку, чтобы проверить обновление на сервере"
            statusBanner = updateCheckStatus
        }
    }

    fun installAvailableUpdate(update: AppUpdateMetadata) {
        if (updateProgressPct != null) return
        updateProgressPct = 1
        scope.launch {
            InAppApkUpdater.downloadAndInstallApk(context, update.apkDownloadUrl) { pct ->
                updateProgressPct = pct
            }.onSuccess {
                updateCheckStatus = "APK скачан — подтвердите установку в Android"
            }.onFailure { err ->
                DiagnosticLog.record(context, "app_update.download_failed", "error_type" to err.javaClass.simpleName)
                statusBanner = "Не удалось скачать обновление. Проверьте интернет и повторите позже."
                updateCheckStatus = "Не удалось скачать обновление"
            }
            updateProgressPct = null
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        DiagnosticLog.record(
            context,
            "vpn.permission_result",
            "granted" to (res.resultCode == Activity.RESULT_OK)
        )
        if (res.resultCode == Activity.RESULT_OK) {
            val uri = selectedNode?.astraUri ?: subToken
            startVpnService(context, uri, transportMode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
        }
    }

    suspend fun selectLabServer(target: String) {
        if (BuildConfig.IS_COMMERCIAL || isSyncingSub) return
        if (tunnelStats.state == "CONNECTED" || tunnelStats.state == "CONNECTING") {
            statusBanner = "Сначала отключите VPN, затем выберите сервер"
            return
        }
        isSyncingSub = true
        statusBanner = null
        if (target == "github") {
            DiagnosticLog.record(context, "github.lab_server.start_requested")
        }
        try {
            prefs.switchLabServer(target)
            favoriteNodeIds = prefs.favoriteNodeIds
            labServer = target
            prefs.githubDemoWssBlocked = target == "github"
            updateControlPlaneUrl(prefs.controlPlaneUrl)
            updateSubToken(prefs.subToken)
            manifest = null
            selectedNode = null
            if (target == "github") {
                prefs.cachedManifestJson = ""
                prefs.selectedNodeId = ""
                prefs.lastAstraUri = ""
                prefs.cachedWsEndpoint = ""
                statusBanner = "Проверяем GitHub-сервер…"
                var lastDiscoveryError: String? = null
                var found: LiveDemoEndpoint? = null
                repo.discoverLiveCloudDemo()
                    .onSuccess { found = it }
                    .onFailure { lastDiscoveryError = it.message ?: it.javaClass.simpleName }
                DiagnosticLog.record(
                    context,
                    "github.demo.initial_discovery_result",
                    "endpoint_found" to (found != null),
                    "wss_verified" to (found?.wssUpgradeVerified ?: false),
                    "host" to DiagnosticLog.host(found?.controlPlaneUrl.orEmpty())
                )
                if (found == null) {
                    DiagnosticLog.record(context, "github.device_flow.required", "reason" to "live_endpoint_unavailable")
                    if (githubLauncher.clientId.isBlank()) {
                        DiagnosticLog.record(context, "github.device_flow.blocked", "reason" to "client_id_missing")
                        githubSetup = true
                        return
                    }
                    statusBanner = "Авторизация GitHub…"
                    val token = githubLauncher.token { code, _ ->
                        DiagnosticLog.record(context, "github.device_code.displayed", "value_logged" to false)
                        githubUserCode = code
                        statusBanner = "Подтвердите вход в GitHub"
                    }
                    githubUserCode = null
                    statusBanner = "Запускаем GitHub-сервер…"
                    githubLauncher.dispatch(token)
                    isWaitingForGithubServer = true
                    statusBanner = "GitHub принял запуск. Ожидаем публичный адрес…"
                    DiagnosticLog.record(context, "github.demo.wait_started", "timeout_sec" to 480)
                    val deadline = android.os.SystemClock.elapsedRealtime() + 8 * 60 * 1000L
                    var discoveryPoll = 0
                    while (found == null && android.os.SystemClock.elapsedRealtime() < deadline) {
                        delay(10000)
                        discoveryPoll++
                        repo.discoverLiveCloudDemo()
                            .onSuccess {
                                found = it
                                lastDiscoveryError = null
                            }
                            .onFailure { error ->
                                lastDiscoveryError = error.message ?: error.javaClass.simpleName
                            }
                    }
                    isWaitingForGithubServer = false
                    if (found == null) {
                        DiagnosticLog.record(
                            context,
                            "github.demo.wait_timeout",
                            "discovery_polls" to discoveryPoll,
                            "last_stage" to "public_endpoint_discovery"
                        )
                    } else {
                        DiagnosticLog.record(
                            context,
                            "github.demo.endpoint_discovered",
                            "discovery_polls" to discoveryPoll,
                            "wss_verified" to found?.wssUpgradeVerified,
                            "host" to DiagnosticLog.host(found?.controlPlaneUrl.orEmpty())
                        )
                    }
                }
                val ready = found ?: throw IllegalStateException(
                    lastDiscoveryError?.let {
                        "GitHub принял запуск, но Lab не получил адрес сервера: $it"
                    } ?: "GitHub принял запуск, но сервер не появился за 8 минут. Повторно нажимать не нужно — проверьте Actions."
                )
                val wssTimedOut = !ready.wssUpgradeVerified &&
                    ready.wssDiagnostic.contains("WSS Upgrade timed out", ignoreCase = true)
                prefs.githubDemoWssBlocked = !ready.wssUpgradeVerified && !wssTimedOut
                DiagnosticLog.record(
                    context,
                    "github.demo.endpoint_selected",
                    "host" to DiagnosticLog.host(ready.controlPlaneUrl),
                    "wss_verified" to ready.wssUpgradeVerified
                )
                updateControlPlaneUrl(ready.controlPlaneUrl)
                updateSubToken(ready.subscriptionToken)
                prefs.controlPlaneUrl = ready.controlPlaneUrl
                prefs.subToken = ready.subscriptionToken
                statusBanner = "Сервер готов. Загружаем подключение…"
                syncSubscription(ready.controlPlaneUrl, ready.subscriptionToken)
                // syncSubscription displays the underlying failure. Do not overwrite it with
                // a generic message, otherwise network/HTTP failures are impossible to diagnose.
                val node = selectedNode
                if (node == null) {
                    DiagnosticLog.record(context, "github.demo.subscription_missing_nodes")
                    if (statusBanner.isNullOrBlank()) statusBanner = "Сервер ответил, но в подписке нет доступных узлов"
                    return
                }
                currentTab = BottomTab.TUNNEL
                if (!ready.wssUpgradeVerified) {
                    val detail = ready.wssDiagnostic.ifBlank { "нет ответа 101 Switching Protocols" }
                    if (!detail.contains("WSS Upgrade timed out", ignoreCase = true)) {
                        prefs.githubDemoWssBlocked = true
                        selectedNode = null
                        prefs.selectedNodeId = ""
                        prefs.lastAstraUri = ""
                        statusBanner = "HTTPS работает, но WSS Upgrade не прошёл: $detail. VPN не запущен."
                        return
                    }
                    // A short-lived discovery timeout is not proof that the VPN handshake will
                    // fail: the Go client has its own WSS rung. Allow one bounded handshake try.
                    prefs.githubDemoWssBlocked = false
                    statusBanner = "Проверка WSS задержалась; пробуем полное рукопожатие VPN…"
                }
                val permission = VpnService.prepare(context)
                if (permission != null) vpnPermissionLauncher.launch(permission)
                else startVpnService(context, node.astraUri, transportMode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
            } else if (subToken.isBlank()) {
                currentTab = BottomTab.PROFILE
                statusBanner = "Для основного сервера введите ключ подписки и нажмите «Активировать подписку»"
            } else {
                syncSubscription(controlPlaneUrl, subToken)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: GitHubClientIdRejected) {
            DiagnosticLog.record(context, "github.lab_server.failed", "error_type" to error.javaClass.simpleName)
            statusBanner = error.message
            githubClientId = githubLauncher.clientId
            githubSetup = true
        } catch (error: Exception) {
            if (target == "github") {
                DiagnosticLog.record(
                    context,
                    "github.lab_server.failed",
                    "error_type" to error.javaClass.simpleName
                )
            }
            statusBanner = if (target == "github") {
                "Не удалось запустить демо-сервер GitHub. Проверьте интернет и повторите попытку."
            } else {
                "Не удалось переключить сервер. Проверьте подключение и повторите попытку."
            }
        } finally {
            githubUserCode = null
            isWaitingForGithubServer = false
            isSyncingSub = false
        }
    }

    // Load installed apps in background + auto-restore saved subscription or deep link on boot
    LaunchedEffect(Unit) {
        launch(Dispatchers.IO) {
            val apps = loadUserInstalledApps(context)
            withContext(Dispatchers.Main) { installedApps = apps }
        }
        if (subToken.isNotBlank()) {
            // Render the last known subscription immediately: the Locations tab used to claim
            // "Подписка ещё не подключена" for the whole first round-trip, and stayed wrong
            // until the user pressed «Обновить» if that round-trip failed.
            if (manifest == null) {
                repo.manifestFromCache(prefs.cachedManifestJson)?.let { cached ->
                    manifest = cached
                    val savedId = prefs.selectedNodeId
                    selectedNode = cached.nodes.firstOrNull { it.id == savedId }
                        ?: cached.nodes.firstOrNull { it.id == cached.recommendedNodeId }
                        ?: cached.nodes.firstOrNull()
                }
            }
            syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = false)
        } else {
            val found = InAppApkUpdater.checkUpdateAvailable(null, prefs.controlPlaneUrl)
            availableUpdate = found
            updateCheckStatus = when {
                found != null -> "Доступна версия ${found.latestVersionName}"
                BuildConfig.IS_COMMERCIAL -> "Активируйте подписку для проверки обновлений"
                else -> "Обновлений не найдено или GitHub временно недоступен"
            }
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
        if (!host.isNullOrBlank()) updateControlPlaneUrl(host!!)
        updateSubToken(tok)
        if (tok.startsWith("astra://")) {
            prefs.lastAstraUri = tok
            prefs.subToken = tok
            currentTab = BottomTab.TUNNEL
            statusBanner = "Ключ доступа активирован — нажмите «ПУСК»"
        } else if (tok.isNotBlank()) {
            syncSubscription(host ?: controlPlaneUrl, tok, switchToTunnelTab = true)
        }
    }

    // Coming back to «Локации» with a key but no servers is almost always a stale cold-start
    // failure, not a real absence of a subscription. Retry once automatically instead of
    // waiting for the user to discover the «Обновить» link.
    LaunchedEffect(currentTab, subToken) {
        if (currentTab == BottomTab.LOCATIONS &&
            subToken.isNotBlank() &&
            manifest?.nodes.isNullOrEmpty() &&
            !isSyncingSub
        ) {
            syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = false)
        }
    }

    // RTT has only one authoritative source: an authenticated keepalive reply carried by the
    // active VPN tunnel. Before connection, the independent RTT is explicitly unavailable.
    LaunchedEffect(selectedNode?.id, tunnelStats.state, tunnelStats.pingRttMs) {
        val node = selectedNode
        if (node == null) {
            locationCheck = ServiceCheckStatus(
                ServiceCheckState.ACTION_REQUIRED,
                "Выберите локацию, чтобы показать её состояние",
                0L
            )
            return@LaunchedEffect
        }

        val checkedAt = System.currentTimeMillis()
        locationCheck = when (tunnelStats.state.uppercase()) {
            "CONNECTED" -> if (tunnelStats.pingRttMs > 0) {
                ServiceCheckStatus(
                    ServiceCheckState.AVAILABLE,
                    "${tunnelStats.pingRttMs} мс · RTT зашифрованного VPN-туннеля",
                    checkedAt
                )
            } else {
                ServiceCheckStatus(
                    ServiceCheckState.AVAILABLE,
                    "VPN-туннель подключён; ожидаем ответ для измерения RTT",
                    checkedAt
                )
            }
            "CONNECTING" -> ServiceCheckStatus(
                ServiceCheckState.CHECKING,
                "Измерим RTT после подключения туннеля",
                checkedAt
            )
            else -> ServiceCheckStatus(
                ServiceCheckState.NOT_APPLICABLE,
                "Независимый RTT недоступен до подключения VPN",
                checkedAt
            )
        }
    }

    fun triggerConnectOrDisconnect() {
        if (tunnelStats.state == "CONNECTED" || tunnelStats.state == "CONNECTING") {
            val stop = Intent(context, AstraVpnService::class.java).apply {
                action = AstraVpnService.ACTION_DISCONNECT
            }
            runCatching { context.startService(stop) }
                .onFailure { error ->
                    DiagnosticLog.record(context, "vpn.stop_service.failed", "error_type" to error.javaClass.simpleName)
                    statusBanner = "Не удалось остановить VPN-сервис. Повторите действие или перезапустите приложение."
                }
        } else if (labServer == "github" && prefs.githubDemoWssBlocked) {
            DiagnosticLog.record(context, "vpn.start.blocked", "reason" to "github_wss_preflight_failed")
            statusBanner = "Зеркало GitHub не прошло WSS-проверку (нужен HTTP 101). VPN не запускаю."
        } else {
            // Honour whatever the user typed on the Profile tab, even if they never pressed
            // "Активировать" (previously the typed key was ignored unless activation ran).
            if (prefs.controlPlaneUrl != controlPlaneUrl) prefs.controlPlaneUrl = controlPlaneUrl
            if (prefs.subToken != subToken) prefs.subToken = subToken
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
                    startVpnService(context, targetUri, transportMode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
                }.onFailure { error ->
                    DiagnosticLog.record(context, "vpn.start_service.failed", "error_type" to error.javaClass.simpleName)
                    statusBanner = "Не удалось запустить VPN. Проверьте разрешение на подключение и выбранную локацию."
                }
            }
        }
    }

    if (githubSetup) {
        AlertDialog(
            onDismissRequest = { githubSetup = false },
            title = { Text("Настройка GitHub для Lab") },
            text = {
                Column {
                    Text("Укажите Client ID вашего GitHub OAuth App с включённым Device Flow. Если GitHub не принял прежний ID, замените его здесь. Пароль и секрет приложения не нужны.")
                    OutlinedTextField(value = githubClientId, onValueChange = { githubClientId = it.trim() },
                        label = { Text("Client ID") }, singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = githubClientId.isNotBlank(), onClick = {
                githubLauncher.clientId = githubClientId
                githubSetup = false
                githubLaunchJob = scope.launch { selectLabServer("github") }
            }) { Text("Продолжить") } },
            dismissButton = { TextButton(onClick = { githubSetup = false }) { Text("Отмена") } }
        )
    }
    githubUserCode?.let { code ->
        AlertDialog(
            onDismissRequest = { githubLaunchJob?.cancel(); githubUserCode = null },
            title = { Text("Подтвердите вход в GitHub") },
            text = { Text("Откройте GitHub и введите код: $code\n\nДоступ нужен для запуска Actions в публичных репозиториях.") },
            confirmButton = { TextButton(onClick = { openExternalUrl(context, "https://github.com/login/device") }) { Text("Открыть GitHub") } },
            dismissButton = { TextButton(onClick = { githubLaunchJob?.cancel(); githubUserCode = null }) { Text("Отмена") } }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(CyberBgTop, CyberBgBottom)))
    ) {
        Scaffold(
            containerColor = Color.Transparent,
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
            CyberAmbientBackground(modifier = Modifier.fillMaxSize())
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
                    activeAddressFamily = tunnelStats.addressFamily,
                    countryLabel = selectedNode?.name.orEmpty(),
                    excludedCount = activeSplitApps().size,
                    onOpenSplitTunnel = { showSplitDialog = true },
                    onOpenSettings = { showSettings = true },
                    planName = planName,
                    planIsTrial = planIsTrial,
                    planExpired = SubscriptionExpiry.isExpired(manifest?.expiresAt.orEmpty())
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
                            onClick = { installAvailableUpdate(upd) },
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
                        onOpenConnectionInfo = {
                            showConnectionInfo = true
                            if (!connectionDiagnosticsRunning && !isSyncingSub && !subscriptionSyncInFlight) {
                                startConnectionDiagnostics()
                            }
                        },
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
                        diceAnimationEnabled = diceAnimationEnabled,
                        rxHistory = rxHistory,
                        txHistory = txHistory,
                        quotaUsedBytes = quotaUsedBytes,
                        quotaLimitBytes = quotaLimitBytes,
                        quotaResetAt = quotaResetAt,
                        planName = planName,
                        planIsTrial = planIsTrial,
                        isSyncing = isSyncingSub,
                        onTogglePower = ::triggerConnectOrDisconnect,
                        onChangeTransport = { mode ->
                            transportMode = mode
                            prefs.transportMode = mode
                            if (tunnelStats.state == "CONNECTED") {
                                val uri = selectedNode?.astraUri ?: subToken
                                startVpnService(context, uri, mode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
                            }
                        },
                        onOpenLocations = { currentTab = BottomTab.LOCATIONS },
                        nodeCount = manifest?.nodes?.size ?: 0,
                        onCopyIp = {
                            val ip = tunnelStats.detail.substringBefore(" ")
                            if (ip.isNotBlank()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("AstraVPN IP", ip))
                                statusBanner = "IP-адрес сервера скопирован: $ip"
                            }
                        },
                        onRefreshSubscription = {
                            if (subToken.isBlank()) {
                                statusBanner = "Сначала активируйте ключ доступа"
                            } else {
                                scope.launch { syncSubscription(controlPlaneUrl, subToken) }
                            }
                        },
                        // «Ввести ключ» — the field lives in Профиль. Go there directly and
                        // say why, instead of leaving a dashboard that looks broken.
                        onOpenProfile = {
                            currentTab = BottomTab.PROFILE
                            if (subToken.isBlank()) {
                                statusBanner = "Вставьте ключ из бота — сервер подставится сам"
                            }
                        },
                        // «QR-код» opens the scanner immediately; it used to bounce to Профиль
                        // and make the user hunt for the camera button.
                        onScanQr = {
                            scanSubscriptionQrCode(
                                context = context,
                                onResult = { scannedHost, tok ->
                                    if (scannedHost != null) updateControlPlaneUrl(scannedHost)
                                    updateSubToken(tok)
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
                        }
                    )

                    BottomTab.LOCATIONS -> LocationsTab(
                        labServer = if (BuildConfig.IS_COMMERCIAL) null else labServer,
                        onSelectLabServer = { target -> githubLaunchJob = scope.launch { selectLabServer(target) } },
                        manifest = manifest,
                        hasKey = subToken.isNotBlank(),
                        selectedNode = selectedNode,
                        favoriteNodeIds = favoriteNodeIds,
                        onToggleFavorite = ::toggleFavoriteNode,
                        isSyncing = isSyncingSub,
                        isWaitingForGithubServer = isWaitingForGithubServer,
                        onRefresh = {
                            scope.launch { syncSubscription(controlPlaneUrl, subToken) }
                        },
                        onSelectNode = { node ->
                            selectedNode = node
                            prefs.selectedNodeId = node.id
                            prefs.lastAstraUri = node.astraUri
                            currentTab = BottomTab.TUNNEL
                            if (tunnelStats.state == "CONNECTED") {
                                startVpnService(context, node.astraUri, transportMode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
                            }
                        },
                        onGoToProfile = { currentTab = BottomTab.PROFILE },
                        onQuickConnect = { rawKey ->
                            val key = rawKey.trim()
                            if (key.isNotBlank()) {
                                updateSubToken(key)
                                scope.launch {
                                    syncSubscription(controlPlaneUrl, key, switchToTunnelTab = true)
                                }
                            }
                        }
                    )

                    BottomTab.PROFILE -> ProfileAndSettingsTab(
                        controlPlaneUrl = controlPlaneUrl,
                        subToken = subToken,
                        currentDeviceName = prefs.deviceName,
                        manifest = manifest,
                        activeServerLabel = selectedNode?.name.orEmpty(),
                        activeTransportLabel = tunnelStats.transport.uppercase(),
                        isSyncing = isSyncingSub,
                        onUrlChange = ::updateControlPlaneUrl,
                        onTokenChange = ::updateSubToken,
                        onScanQr = {
                            scanSubscriptionQrCode(
                                context = context,
                                onResult = { scannedHost, tok ->
                                    if (scannedHost != null) updateControlPlaneUrl(scannedHost)
                                    updateSubToken(tok)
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
                            updateControlPlaneUrl(url)
                            updateSubToken(tok)
                            scope.launch {
                                syncSubscription(url, tok, switchToTunnelTab = true)
                            }
                        },
                        onConnectLiveCloudDemo = {
                            githubLaunchJob = scope.launch { selectLabServer("github") }
                        },
                        onResetDevices = {
                            scope.launch {
                                isSyncingSub = true
                                repo.resetBoundDevices(controlPlaneUrl, subToken, prefs.deviceId, prefs.deviceName)
                                    .onSuccess { updated ->
                                        manifest = updated
                                        statusBanner = "Старые смартфоны отвязаны от подписки"
                                    }
                                    .onFailure { err ->
                                        DiagnosticLog.record(
                                            context,
                                            "subscription.devices_reset.failed",
                                            "error_type" to err.javaClass.simpleName,
                                            "http_status" to (err as? SubscriptionHttpException)?.statusCode
                                        )
                                        statusBanner = "Не удалось сбросить список устройств. ${friendlySubscriptionError(err)}"
                                    }
                                isSyncingSub = false
                            }
                        },
                        onOpenSettings = { showSettings = true }
                    )
                }
            }
        }
    }

    if (showConnectionInfo) {
        ConnectionInfoDialog(
            tunnelStats = tunnelStats,
            selectedNodeName = selectedNode?.name,
            controlPlaneCheck = controlPlaneCheck,
            subscriptionCheck = subscriptionCheck,
            locationCheck = locationCheck,
            isChecking = connectionDiagnosticsRunning || isSyncingSub || subscriptionSyncInFlight,
            report = connectionDiagnosticsReport,
            onCheckAgain = ::checkConnectionAgain,
            onDismiss = { showConnectionInfo = false }
        )
    }

    if (showLegalGlobal) {
        LegalDialog(
            privacyUrl = manifest?.privacyUrl.orEmpty(),
            onDismiss = { showLegalGlobal = false }
        )
    }

    // Full-screen settings, opened from the gear in the top bar
    if (showSettings) {
        SettingsScreen(
            controlPlaneUrl = controlPlaneUrl,
            subToken = subToken,
            currentDeviceName = prefs.deviceName,
            manifest = manifest,
            availableUpdate = availableUpdate,
            updateProgressPct = updateProgressPct,
            updateCheckStatus = updateCheckStatus,
            connectionDiagnosticsRunning = connectionDiagnosticsRunning,
            diceAnimationEnabled = diceAnimationEnabled,
            killSwitchEnabled = killSwitchEnabled,
            autoStartEnabled = autoStartOnBoot,
            excludedAppsCount = activeSplitApps().size,
            transportMode = transportMode,
            isSyncing = isSyncingSub,
            onClose = { showSettings = false },
            onOpenConnectionInfo = {
                showConnectionInfo = true
                if (!connectionDiagnosticsRunning && !isSyncingSub && !subscriptionSyncInFlight) {
                    startConnectionDiagnostics()
                }
            },
            onCheckForUpdates = ::checkForUpdatesNow,
            onInstallUpdate = { availableUpdate?.let(::installAvailableUpdate) },
            onToggleDiceAnimation = { enabled ->
                diceAnimationEnabled = enabled
                prefs.diceAnimationEnabled = enabled
            },
            onUrlChange = ::updateControlPlaneUrl,
            onTokenChange = ::updateSubToken,
            onScanQr = {
                scanSubscriptionQrCode(
                    context = context,
                    onResult = { scannedHost, tok ->
                        if (scannedHost != null) updateControlPlaneUrl(scannedHost)
                        updateSubToken(tok)
                        scope.launch {
                            syncSubscription(scannedHost ?: controlPlaneUrl, tok, switchToTunnelTab = false)
                        }
                    },
                    onError = { err -> statusBanner = err }
                )
            },
            onActivateSub = {
                scope.launch { syncSubscription(controlPlaneUrl, subToken, switchToTunnelTab = false) }
            },
            onResetDevices = {
                scope.launch {
                    isSyncingSub = true
                    repo.resetBoundDevices(controlPlaneUrl, subToken, prefs.deviceId, prefs.deviceName)
                        .onSuccess { updated ->
                            manifest = updated
                            statusBanner = "Старые смартфоны отвязаны от подписки"
                        }
                        .onFailure { err ->
                            DiagnosticLog.record(
                                context,
                                "subscription.devices_reset.failed",
                                "error_type" to err.javaClass.simpleName,
                                "http_status" to (err as? SubscriptionHttpException)?.statusCode
                            )
                            statusBanner = "Не удалось сбросить список устройств. ${friendlySubscriptionError(err)}"
                        }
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
            onOpenSplitApps = { showSplitDialog = true },
            onChangeTransport = { mode ->
                transportMode = mode
                prefs.transportMode = mode
                if (tunnelStats.state == "CONNECTED") {
                    val uri = selectedNode?.astraUri ?: subToken
                    startVpnService(context, uri, mode, killSwitchEnabled, activeSplitApps(), splitOnlySelected)
                }
            },
            onOpenSupport = {
                val link = manifest?.supportUrl.orEmpty().ifBlank { prefs.supportTelegram }
                if (link.isBlank()) statusBanner = "Поддержка: свяжитесь с продавцом подписки"
                else openExternalUrl(context, link)
            },
            onOpenRenew = {
                val link = manifest?.botRenewUrl.orEmpty().ifBlank { prefs.supportTelegram }
                if (link.isBlank()) statusBanner = "Ссылка на продление не настроена"
                else openExternalUrl(context, link)
            },
            onOpenLegal = { showLegalGlobal = true },
            onShareDiagnostics = {
                runCatching { DiagnosticLog.share(context) }
                    .onFailure { statusBanner = "Не удалось открыть отправку журнала (${it.javaClass.simpleName})" }
            },
            onLogout = {
                updateSubToken("")
                manifest = null
                selectedNode = null
                showSettings = false
                currentTab = BottomTab.TUNNEL
                statusBanner = "Ключ удалён — вставьте новый в Настройках"
            }
        )
    }

    if (showSplitDialog) {
        // The dialog edits one of two independent selections: the bypass list (normal mode)
        // or the allow list (only-selected mode). Keeping them apart means flipping the
        // switch never rewrites what the user painstakingly ticked.
        val activeSet = if (splitOnlySelected) allowedApps else excludedApps
        fun commitSelection(updated: Set<String>) {
            if (splitOnlySelected) {
                allowedApps = updated
                prefs.allowedApps = updated
            } else {
                excludedApps = updated
                prefs.excludedApps = updated
            }
        }
        SplitTunnelingDialog(
            installedApps = installedApps,
            excludedPackages = activeSet,
            onlySelected = splitOnlySelected,
            onToggleOnlySelected = { value ->
                splitOnlySelected = value
                prefs.splitOnlySelected = value
            },
            onApplyRuPreset = {
                val matched = RuPreset.match(installedApps.map { InstalledAppLite(it.packageName, it.label) })
                commitSelection(activeSet + matched)
                statusBanner = if (matched.isEmpty()) {
                    "Не найдено приложений РФ — отметьте банки вручную ниже"
                } else if (splitOnlySelected) {
                    "Пресет РФ применён: ${matched.size} приложений пойдут через VPN"
                } else {
                    "Пресет РФ включён: ${matched.size} приложений идут напрямую мимо VPN"
                }
            },
            onTogglePackage = { pkg ->
                commitSelection(if (activeSet.contains(pkg)) activeSet - pkg else activeSet + pkg)
            },
            onDismiss = {
                showSplitDialog = false
                if (tunnelStats.state == "CONNECTED") {
                    val uri = selectedNode?.astraUri ?: subToken
                    val list = if (splitOnlySelected) allowedApps else excludedApps
                    startVpnService(context, uri, transportMode, killSwitchEnabled, list, splitOnlySelected)
                }
            }
        )
    }

        AstraSplashOverlay(visible = showBootSplash && !showSettings)
    }
}

@Composable
private fun TopCyberHeader(
    isConnected: Boolean,
    isConnecting: Boolean,
    activeProto: String,
    activeAddressFamily: String,
    countryLabel: String,
    planName: String,
    planIsTrial: Boolean,
    planExpired: Boolean,
    excludedCount: Int,
    onOpenSplitTunnel: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val familyBadge = when (activeAddressFamily.lowercase()) {
        "ipv4" -> "IPv4"
        "ipv6" -> "IPv6"
        else -> ""
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f, fill = false)
        ) {
            // Glass shield wordmark — the same silhouette as the launcher icon
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(42.dp)
                    .shadow(
                        elevation = 12.dp,
                        shape = RoundedCornerShape(13.dp),
                        clip = false,
                        ambientColor = CyberCyan.copy(alpha = 0.55f),
                        spotColor = CyberCyan
                    )
                    .clip(RoundedCornerShape(13.dp))
                    .background(
                        Brush.linearGradient(
                            if (isConnected) listOf(Color(0xFF06281F), Color(0xFF0B3B4A))
                            else listOf(Color(0xFF0A1226), Color(0xFF0D2338))
                        )
                    )
                    .border(
                        1.dp,
                        Brush.verticalGradient(
                            listOf(
                                Color.White.copy(alpha = 0.30f),
                                (if (isConnected) CyberEmeraldBright else CyberCyan).copy(alpha = 0.45f)
                            )
                        ),
                        RoundedCornerShape(13.dp)
                    )
            ) {
                AstraShieldMark(
                    modifier = Modifier.size(24.dp),
                    glow = if (isConnected) CyberEmeraldBright else CyberCyan,
                    core = if (isConnected) CyberCyan else CyberEmeraldBright
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (BuildConfig.IS_COMMERCIAL) "AstraVPN" else "AstraVPN Lab",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.3).sp,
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
                            text = if (isConnected) familyBadge.ifBlank { activeProto.ifBlank { "VPN" } } else "PRO",
                            color = if (isConnected) CyberEmeraldBright else CyberCyan,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.6.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
                Text(
                    text = when {
                        isConnected && countryLabel.isNotBlank() -> countryLabel
                        isConnected -> "Соединение защищено"
                        isConnecting -> "Устанавливаем соединение…"
                        else -> "Трафик виден провайдеру"
                    },
                    color = if (isConnected) CyberEmeraldBright else CyberTextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(7.dp))

        // Tariff badge — TRIAL / PRO / MAX, red once the subscription lapses
        if (planBadgeLabel(planName, planIsTrial).isNotBlank()) {
            PlanBadge(
                planName = planName,
                isTrial = planIsTrial,
                isExpired = planExpired
            )
            Spacer(modifier = Modifier.width(6.dp))
        }

        // Split-tunneling shortcut: icon + count, never wraps
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(Brush.verticalGradient(listOf(CyberSurfaceRaised, CyberSurfaceSunken)))
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(13.dp))
                .pressable(
                    scaleDown = 0.94f,
                    accessibilityLabel = "Настроить раздельное туннелирование",
                    accessibilityStateDescription = "Приложений в списке: $excludedCount",
                    onClick = onOpenSplitTunnel
                )
                .padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            AstraIcon(AstraIconKind.SPLIT, iconSize = 13.dp, tint = CyberCyan)
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "$excludedCount",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(modifier = Modifier.width(6.dp))

        // Gear: single entry point to every setting in the app
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.verticalGradient(listOf(CyberSurfaceRaised, CyberSurfaceSunken)))
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
                .pressable(
                    scaleDown = 0.92f,
                    accessibilityLabel = "Открыть настройки",
                    onClick = onOpenSettings
                )
        ) {
            AstraIcon(AstraIconKind.GEAR, iconSize = 16.dp, tint = CyberCyan)
        }
    }
}

/**
 * Turns protocol-level failures into something a customer can act on.
 * The raw detail ("handshake timeout", "connection refused") means nothing to a paying user,
 * so each known cause gets a suggestion instead.
 */
private fun friendlyTunnelError(detail: String): String {
    val d = detail.lowercase()
    return when {
        detail.isBlank() -> "Не удалось подключить VPN. Проверьте интернет и попробуйте ещё раз."
        d.contains("timeout") || d.contains("таймаут") ->
            "VPN-сервер не ответил. Проверьте интернет и повторите подключение."
        d.contains("refused") || d.contains("unreachable") || d.contains("нет сети") ->
            "Не удалось связаться с VPN-сервером. Проверьте интернет и повторите подключение."
        d.contains("quota") || d.contains("traffic") || d.contains("лимит") ->
            "Закончился трафик по тарифу. Проверьте подписку или обратитесь в поддержку."
        d.contains("expired") || d.contains("истек") ->
            "Подписка истекла. Проверьте статус подписки и обратитесь к продавцу для продления."
        d.contains("auth") || d.contains("unauthorized") || d.contains("ключ") ->
            "Сервер VPN не принял ключ. Проверьте, что используете актуальный ключ из бота."
        else -> "Не удалось установить VPN-туннель. Проверьте интернет; при повторе отправьте журнал диагностики."
    }
}

@Composable
private fun ConnectionCheckRow(
    title: String,
    check: ServiceCheckStatus,
    currentStatus: Boolean = false
) {
    val accent = when (check.state) {
        ServiceCheckState.AVAILABLE -> CyberEmeraldBright
        ServiceCheckState.CHECKING, ServiceCheckState.ACTION_REQUIRED -> CyberAmber
        ServiceCheckState.PROBLEM -> CyberRed
        ServiceCheckState.UNKNOWN, ServiceCheckState.NOT_APPLICABLE -> CyberTextDim
    }
    val timeLabel = when {
        check.state == ServiceCheckState.CHECKING -> "Проверяем…"
        currentStatus -> "Текущий статус"
        check.checkedAtMillis > 0L -> "Последняя: ${DateFormat.format("HH:mm", check.checkedAtMillis)}"
        else -> "Ещё не проверяли"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = title,
                color = Color.White,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = timeLabel,
                color = CyberTextDim,
                fontSize = 9.sp,
                maxLines = 1,
                softWrap = false
            )
        }
        Text(
            text = check.message,
            color = if (check.state == ServiceCheckState.PROBLEM) Color(0xFFFCA5A5) else CyberTextMuted,
            fontSize = 10.5.sp,
            lineHeight = 14.sp,
            modifier = Modifier.padding(start = 15.dp, top = 2.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ConnectionInfoButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    ) {
        AstraIcon(AstraIconKind.INFO, iconSize = 16.dp, tint = CyberCyan)
        Spacer(modifier = Modifier.width(9.dp))
        Text(
            "Состояние соединения",
            color = CyberCyan,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Start,
            maxLines = 1,
            softWrap = false
        )
        AstraIcon(AstraIconKind.CHEVRON_RIGHT, iconSize = 15.dp, tint = CyberTextDim)
    }
}

@Composable
private fun ConnectionInfoDialog(
    tunnelStats: TunnelRuntimeStats,
    selectedNodeName: String?,
    controlPlaneCheck: ServiceCheckStatus,
    subscriptionCheck: ServiceCheckStatus,
    locationCheck: ServiceCheckStatus,
    isChecking: Boolean,
    report: String,
    onCheckAgain: () -> Unit,
    onDismiss: () -> Unit
) {
    val tunnelCheck = when (tunnelStats.state.uppercase()) {
        "CONNECTED" -> if (tunnelStats.serverSilenceSec >= 25L) {
            ServiceCheckStatus(
                ServiceCheckState.PROBLEM,
                "Туннель подключён, но давно нет ответа от VPN-сервера",
                0L
            )
        } else {
            ServiceCheckStatus(ServiceCheckState.AVAILABLE, "VPN-туннель подключён", 0L)
        }
        "CONNECTING" -> ServiceCheckStatus(ServiceCheckState.CHECKING, "Подключаем VPN-туннель…", 0L)
        "ERROR" -> ServiceCheckStatus(ServiceCheckState.PROBLEM, friendlyTunnelError(tunnelStats.detail), 0L)
        else -> ServiceCheckStatus(ServiceCheckState.UNKNOWN, "VPN-туннель выключен", 0L)
    }
    val selectedLocationCheck = if (selectedNodeName.isNullOrBlank()) {
        ServiceCheckStatus(ServiceCheckState.ACTION_REQUIRED, "Сначала выберите локацию", 0L)
    } else {
        locationCheck
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Состояние соединения") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ConnectionCheckRow("VPN-туннель", tunnelCheck, currentStatus = true)
                ConnectionCheckRow("Сервер управления", controlPlaneCheck)
                ConnectionCheckRow("Подписка", subscriptionCheck)
                ConnectionCheckRow(
                    title = if (selectedNodeName.isNullOrBlank()) "Задержка до локации" else "Задержка · $selectedNodeName",
                    check = selectedLocationCheck
                )
                Text(
                    text = report.ifBlank { "Нажмите «Проверить снова», чтобы обновить состояние." },
                    color = CyberTextMuted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть", color = CyberCyan)
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isChecking,
                onClick = onCheckAgain
            ) {
                Text(
                    if (isChecking) "Проверяем…" else "Проверить снова",
                    color = if (isChecking) CyberTextDim else CyberCyan
                )
            }
        }
    )
}

@Composable
internal fun TunnelDashboardTab(
    tunnelStats: TunnelRuntimeStats,
    selectedNode: VpnNodeItem?,
    manifest: SubscriptionManifest?,
    onOpenConnectionInfo: () -> Unit,
    nodeCount: Int,
    onOpenRenew: () -> Unit,
    onOpenSupport: () -> Unit,
    transportMode: String,
    diceAnimationEnabled: Boolean,
    rxHistory: List<Long>,
    txHistory: List<Long>,
    quotaUsedBytes: Long,
    quotaLimitBytes: Long,
    quotaResetAt: String,
    planName: String,
    planIsTrial: Boolean,
    isSyncing: Boolean,
    onTogglePower: () -> Unit,
    onChangeTransport: (String) -> Unit,
    onOpenLocations: () -> Unit,
    onCopyIp: () -> Unit,
    onRefreshSubscription: () -> Unit,
    onOpenProfile: () -> Unit,
    onScanQr: () -> Unit
) {
    val context = LocalContext.current
    val isConnected = tunnelStats.state == "CONNECTED"
    val isConnecting = tunnelStats.state == "CONNECTING"
    val isError = tunnelStats.state == "ERROR"
    val isStale = isConnected && tunnelStats.serverSilenceSec >= 25L
    val activeTunnelRttMs = tunnelStats.pingRttMs.takeIf { isConnected && it > 0 }

    val expiresAt = manifest?.expiresAt.orEmpty()
    val hasExpiry = SubscriptionExpiry.parse(expiresAt) != null
    val expired = hasExpiry && SubscriptionExpiry.isExpired(expiresAt)
    val daysLeft = if (hasExpiry) SubscriptionExpiry.daysLeft(expiresAt) else null
    // Warn a week ahead: a monthly plan now gives the client two weekends to act instead of one.
    val expiringSoon = daysLeft != null && daysLeft >= 0L && daysLeft <= 7L

    val assignedIp = tunnelStats.detail.substringBefore(" ").takeIf { it.count { ch -> ch == '.' } == 3 && isConnected }

    // First launch with no key: the dashboard would be a dead end (grey timer, orb that
    // silently bounces to Profile). Show one clear call to action instead.
    val needsOnboarding = manifest == null && !isConnected && !isConnecting

    // Hero content cross-fades instead of snapping when the tunnel changes state
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        StatusPill(
            isConnected = isConnected,
            isConnecting = isConnecting,
            isError = isError,
            serverSilenceSec = tunnelStats.serverSilenceSec
        )

        if (needsOnboarding) {
            Spacer(modifier = Modifier.height(14.dp))
            PanelCard(
                modifier = Modifier.fillMaxWidth(),
                highlightBorder = CyberCyan.copy(alpha = 0.45f),
                contentPadding = 16.dp
            ) {
                Text(
                    "Один шаг до подключения",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Вставьте ключ из Telegram-бота (начинается с sub_) или нажмите «QR-код». Адрес сервера уже вшит — вводить его не нужно.",
                    color = CyberTextMuted,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(12.dp))
                // Two different doors, not the same one twice. Both buttons used to call
                // onOpenQr, so «QR-код» silently dropped the user on the Profile screen and
                // did nothing else — the most common first-launch confusion there is.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onOpenProfile,
                        colors = ButtonDefaults.buttonColors(containerColor = CyberEmeraldBright),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "Ввести ключ",
                            color = Color(0xFF041019),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    OutlinedButton(
                        onClick = onScanQr,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "QR-код",
                            color = CyberCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        Spacer(modifier = Modifier.height(10.dp))

        AnimatedContent(
            targetState = when {
                isError -> "Ошибка соединения"
                isStale -> "Сервер не отвечает"
                isConnected -> "Туннель подключён"
                isConnecting -> "Устанавливаем туннель…"
                else -> "VPN выключен"
            },
            transitionSpec = {
                (fadeIn(tween(260)) + slideInVertically(tween(260)) { it / 6 })
                    .togetherWith(fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 8 })
            },
            label = "heroTitle"
        ) { title ->
            Text(
                text = title,
                color = if (isConnected) Color.White else Color(0xFFDCE5F2),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(modifier = Modifier.height(3.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            AstraIcon(
                kind = AstraIconKind.GLOBE,
                iconSize = 11.dp,
                tint = if (isConnected) CyberCyan else CyberTextDim
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = when {
                    isError -> friendlyTunnelError(tunnelStats.detail)
                    isConnecting -> "Пожалуйста, подождите"
                    isConnected -> "${selectedNode?.name ?: "Сервер"} · VPN-туннель"
                    else -> if (BuildConfig.IS_COMMERCIAL) {
                        "Нажмите на кубик, чтобы защититься"
                    } else {
                        "Нажмите на сферу, чтобы защититься"
                    }
                },
                color = if (isError) Color(0xFFFCA5A5) else CyberTextMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // High-contrast timer remains readable even when the VPN is off; state colors are
        // paired with the visible status text above and a single descriptive TalkBack node.
        val sessionTimer = formatDurationHms(tunnelStats.uptimeSec)
        val timerColor = when {
            isError -> Color(0xFFFCA5A5)
            isStale || isConnecting -> Color(0xFFFDE68A)
            isConnected -> Color.White
            else -> Color(0xFFC7D2E0)
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.clearAndSetSemantics {
                contentDescription = "Время подключения: ${formatDurationCompact(tunnelStats.uptimeSec)}"
            }
        ) {
            Text(
                text = sessionTimer,
                color = timerColor,
                fontSize = 46.sp,
                fontWeight = FontWeight.Light,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.sp,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = "ВРЕМЯ ПОДКЛЮЧЕНИЯ",
                color = CyberTextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.6.sp,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(modifier = Modifier.height(2.dp))

        val transportLabel = when (transportMode) {
            "tls" -> "ОБХОД БЛОКИРОВОК"
            "udp" -> "БЫСТРЫЙ UDP"
            else -> "АВТО-РЕЖИМ"
        }
        CyberPowerOrb(
            isConnected = isConnected && !isStale,
            isConnecting = isConnecting,
            isStale = isStale,
            isError = isError,
            transportLabel = transportLabel,
            diceAnimationEnabled = diceAnimationEnabled,
            onClick = onTogglePower
        )
        if (BuildConfig.IS_COMMERCIAL) {
            ProConnectionStatus(
                isConnected = isConnected && !isStale,
                isConnecting = isConnecting,
                isStale = isStale,
                transportLabel = transportLabel,
                isError = isError
            )
        }

        // Subscription lifecycle card (expiry / renew / support) — commercial customers only
        if (expired || expiringSoon) {
            PanelCard(
                modifier = Modifier.fillMaxWidth(),
                highlightBorder = if (expired) Color(0x66F87171) else Color(0x66FBBF24),
                contentPadding = 14.dp
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background((if (expired) CyberRed else CyberAmber).copy(alpha = 0.16f))
                    ) {
                        AstraIcon(
                            kind = if (expired) AstraIconKind.CLOSE else AstraIconKind.CLOCK,
                            iconSize = 14.dp,
                            tint = if (expired) CyberRed else CyberAmber
                        )
                    }
                    Spacer(modifier = Modifier.width(9.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (expired) "Подписка истекла" else "Подписка скоро закончится",
                            color = if (expired) Color(0xFFFCA5A5) else Color(0xFFFCD34D),
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = if (expired) {
                                "Доступ к серверам приостановлен"
                            } else {
                                // Sub-day precision matters on the last day, where "0 дней"
                                // hides the fact that several hours are still left.
                                "${SubscriptionExpiry.humanLeftPrecise(expiresAt)} · до ${SubscriptionExpiry.humanDate(expiresAt)}"
                            },
                            color = CyberTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onOpenRenew,
                        colors = ButtonDefaults.buttonColors(containerColor = CyberEmeraldBright),
                        shape = RoundedCornerShape(13.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "Продлить",
                            color = Color(0xFF041019),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenSupport,
                        shape = RoundedCornerShape(13.dp),
                        modifier = Modifier.weight(1f)
                    ) {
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

        // Selected server card (tap → Locations)
        PanelCard(
            modifier = Modifier
                .fillMaxWidth()
                .pressable(scaleDown = 0.98f, haptic = false, onClick = onOpenLocations),
            highlightBorder = if (isConnected) CyberEmeraldBright else CyberPanelBorder,
            contentPadding = 13.dp
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF111A2E))
                            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(12.dp))
                    ) {
                        Text(
                            text = countryCodeToFlag(selectedNode?.countryCode ?: "NL"),
                            fontSize = 19.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(11.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedNode?.name ?: "Выбрать сервер",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (selectedNode != null) {
                                val latencyLabel = when {
                                    isConnected && activeTunnelRttMs != null -> "RTT VPN ${activeTunnelRttMs} мс"
                                    isConnected -> "VPN подключён · RTT ожидается"
                                    isConnecting -> "RTT измерим после подключения"
                                    selectedNode.latencyMs > 0 -> "Оценка сервера ≈${selectedNode.latencyMs} мс"
                                    else -> "RTT доступен после подключения"
                                }
                                "$latencyLabel · ${selectedNode.loadPercent}% загрузка"
                            } else {
                                "Нажмите, чтобы выбрать"
                            },
                            color = CyberTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (selectedNode != null) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = when {
                                isConnected -> activeTunnelRttMs?.toString() ?: "—"
                                isConnecting -> "—"
                                selectedNode.latencyMs > 0 -> "≈${selectedNode.latencyMs}"
                                else -> "—"
                            },
                            color = if (activeTunnelRttMs != null) CyberEmeraldBright else CyberTextDim,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1
                        )
                        Text(
                            text = when {
                                isConnected -> "VPN RTT"
                                isConnecting -> "RTT"
                                selectedNode.latencyMs > 0 -> "ОЦЕНКА"
                                else -> "RTT"
                            },
                            color = CyberTextDim,
                            fontSize = 8.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            maxLines = 1
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                AstraIcon(AstraIconKind.CHEVRON_RIGHT, iconSize = 15.dp, tint = CyberTextDim)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        ConnectionInfoButton(onClick = onOpenConnectionInfo)

        Spacer(modifier = Modifier.height(10.dp))

        // Quick actions — new: copy IP, refresh subscription, one-tap QR/connect link
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            QuickActionChip(
                icon = AstraIconKind.COPY,
                label = "IP",
                accessibilityLabel = "Скопировать IP-адрес",
                accent = CyberCyan,
                enabled = assignedIp != null,
                modifier = Modifier.weight(1f),
                onClick = onCopyIp
            )
            QuickActionChip(
                icon = AstraIconKind.REFRESH,
                label = if (isSyncing) "Обновление" else "Обновить",
                accessibilityLabel = "Обновить подписку",
                accent = CyberEmeraldBright,
                loading = isSyncing,
                modifier = Modifier.weight(1.15f),
                onClick = onRefreshSubscription
            )
            QuickActionChip(
                icon = AstraIconKind.QR,
                label = "QR-код",
                accessibilityLabel = "Сканировать QR-код",
                accent = CyberBlue,
                modifier = Modifier.weight(1.1f),
                onClick = onScanQr
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Transport selector
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(15.dp))
                .background(Color(0xF00A1122))
                .border(1.dp, Color(0x1F94A3B8), RoundedCornerShape(15.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(
                Triple("auto", "Авто", AstraIconKind.BOLT),
                Triple("udp", "Быстрый", AstraIconKind.GAUGE),
                Triple("tls", "Обход", AstraIconKind.SHIELD)
            ).forEach { (mode, label, icon) ->
                val active = transportMode == mode
                Row(
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(11.dp))
                        .background(
                            if (active) Brush.horizontalGradient(listOf(Color(0xFF0E7490), Color(0xFF0284C7)))
                            else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .heightIn(min = 48.dp)
                        .pressable(
                            scaleDown = 0.95f,
                            accessibilityLabel = "Режим соединения: $label",
                            accessibilityStateDescription = if (active) "Выбран" else "Не выбран",
                            onClick = { onChangeTransport(mode) }
                        )
                        .padding(vertical = 9.dp)
                ) {
                    AstraIcon(
                        kind = icon,
                        iconSize = 12.dp,
                        tint = if (active) Color.White else CyberTextMuted
                    )
                    Spacer(modifier = Modifier.width(5.dp))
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

        Spacer(modifier = Modifier.height(12.dp))

        // Live speed tiles
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            SpeedTile(
                label = "Загрузка",
                speedLabel = formatSpeedCompact(tunnelStats.rxBps),
                peakLabel = "Пик: ${formatSpeedCompact(rxHistory.maxOrNull() ?: 0L)}",
                accent = CyberEmeraldBright,
                icon = AstraIconKind.ARROW_DOWN,
                samples = rxHistory,
                modifier = Modifier.weight(1f)
            )
            SpeedTile(
                label = "Отдача",
                speedLabel = formatSpeedCompact(tunnelStats.txBps),
                peakLabel = "Пик: ${formatSpeedCompact(txHistory.maxOrNull() ?: 0L)}",
                accent = CyberCyan,
                icon = AstraIconKind.ARROW_UP,
                samples = txHistory,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(9.dp))

        SessionSummaryCard(
            uptimeSec = tunnelStats.uptimeSec,
            rxBytes = tunnelStats.rxBytes,
            txBytes = tunnelStats.txBytes,
            modifier = Modifier.fillMaxWidth()
        )

        // Monthly quota on the dashboard stays deliberately short — the full customer dossier
        // (plan, expiry, devices, key) lives in the Profile tab.
        if (planName.isNotBlank() || quotaLimitBytes > 0L) {
            Spacer(modifier = Modifier.height(9.dp))
            TrafficQuotaCard(
                usedBytes = quotaUsedBytes,
                limitBytes = quotaLimitBytes,
                resetAtIso = quotaResetAt,
                isTrial = planIsTrial,
                modifier = Modifier.fillMaxWidth(),
                onUpgrade = onOpenRenew
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Trust footer
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = 6.dp)
        ) {
            AstraIcon(AstraIconKind.LOCK, iconSize = 11.dp, tint = CyberTextDim)
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "X25519 · AES-256-GCM · ${if (isConnected) tunnelStats.transport.uppercase().ifBlank { "UDP" } else "UDP / TLS 1.3"}",
                color = CyberTextDim,
                fontSize = 9.5.sp,
                letterSpacing = 0.4.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun LocationsTab(
    labServer: String?,
    onSelectLabServer: (String) -> Unit,
    manifest: SubscriptionManifest?,
    hasKey: Boolean,
    selectedNode: VpnNodeItem?,
    favoriteNodeIds: Set<String>,
    onToggleFavorite: (String) -> Unit,
    isSyncing: Boolean,
    isWaitingForGithubServer: Boolean,
    onRefresh: () -> Unit,
    onSelectNode: (VpnNodeItem) -> Unit,
    onGoToProfile: () -> Unit,
    onQuickConnect: (String) -> Unit
) {
    var quickKey by remember { mutableStateOf("") }
    var favoritesOnly by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    if (labServer != null) "Серверы" else "Страны и серверы",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
                Text(
                    "RTT туннеля — после подключения; до этого показана оценка сервера",
                    color = CyberTextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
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

        if (labServer != null) {
            for ((id, title) in listOf("main" to "Основной сервер AstraVPN", "github" to "GitHub демо-сервер")) {
                PanelCard(
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !isSyncing) { onSelectLabServer(id) },
                    highlightBorder = if (labServer == id) CyberCyan else CyberPanelBorder
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        if (labServer == id) Text("Выбран", color = CyberCyan, fontSize = 11.sp)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
        }

        val nodes = manifest?.nodes.orEmpty()
        val favoriteCount = nodes.count { it.id in favoriteNodeIds }
        val visibleNodes = if (favoritesOnly) nodes.filter { it.id in favoriteNodeIds } else nodes
        val fastestNode = visibleNodes
            .filter { it.latencyMs > 0 }
            .minByOrNull { it.latencyMs }
        val orderedNodes = visibleNodes
            .sortedWith(
                compareBy<VpnNodeItem> { if (it.id in favoriteNodeIds) 0 else 1 }
                    .thenBy { it.latencyMs.takeIf { latency -> latency > 0 } ?: Int.MAX_VALUE }
            )
        if (nodes.isEmpty()) {
            // Distinguish three genuinely different situations. Showing "подписка не подключена"
            // while a valid key was already stored made the app look broken: the tunnel was up
            // and the server list simply had not been fetched yet.
            PanelCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = if (hasKey) "Список серверов не загружен" else "Подписка ещё не подключена",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (hasKey) {
                        when {
                            isWaitingForGithubServer -> "GitHub Actions запускает сервер. Список появится после проверки публичного туннеля…"
                            isSyncing -> "Запрашиваем список у сервера…"
                            else -> "Ключ сохранён, но сервер не ответил. Нажмите «Обновить» или проверьте связь."
                        }
                    } else {
                        "Вставьте ключ доступа из Telegram-бота — список стран появится здесь же."
                    },
                    color = CyberTextMuted,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                // Inline key entry: without it the user has to bounce to «Профиль» and back,
                // which on a first install is exactly where people give up.
                OutlinedTextField(
                    value = quickKey,
                    onValueChange = { quickKey = it },
                    label = { Text("Ключ доступа (sub_…)", fontSize = 11.sp) },
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Go,
                        autoCorrect = false,
                        capitalization = KeyboardCapitalization.None
                    ),
                    keyboardActions = KeyboardActions(onGo = { onQuickConnect(quickKey) }),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { onQuickConnect(quickKey) },
                        enabled = quickKey.isNotBlank() && !isSyncing,
                        colors = ButtonDefaults.buttonColors(containerColor = CyberEmeraldBright),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            when {
                                isWaitingForGithubServer -> "Запуск сервера…"
                                isSyncing -> "Загрузка…"
                                else -> "Подключить"
                            },
                            color = Color(0xFF041019),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    OutlinedButton(
                        onClick = onGoToProfile,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            "Все настройки",
                            color = CyberCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        } else if (labServer == null || nodes.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { favoritesOnly = false }) {
                    Text(
                        "Все (${nodes.size})",
                        color = if (favoritesOnly) CyberTextMuted else CyberCyan,
                        fontWeight = if (favoritesOnly) FontWeight.Medium else FontWeight.Bold
                    )
                }
                TextButton(onClick = { favoritesOnly = true }, enabled = favoriteCount > 0) {
                    Text(
                        "Избранные ($favoriteCount)",
                        color = if (favoritesOnly) CyberCyan else CyberTextMuted,
                        fontWeight = if (favoritesOnly) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
            fastestNode
                ?.takeIf { visibleNodes.size > 1 && it.id != selectedNode?.id }
                ?.let { node ->
                    TextButton(
                        onClick = { onSelectNode(node) },
                        enabled = !isSyncing,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 2.dp)
                    ) {
                        Text(
                            "Лучшая оценка сервера: ${node.name} · ${node.latencyMs} мс",
                            color = CyberEmeraldBright,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            if (labServer != null) {
                Text("Локации выбранного сервера", color = CyberTextMuted, fontSize = 12.sp)
                Spacer(modifier = Modifier.height(8.dp))
            }
            if (favoritesOnly && orderedNodes.isEmpty()) {
                PanelCard(modifier = Modifier.fillMaxWidth()) {
                    Text("Пока нет избранных серверов", color = Color.White, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Отметьте сервер звёздочкой, чтобы он появился здесь.", color = CyberTextMuted, fontSize = 12.sp)
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    items(orderedNodes, key = { it.id }) { node ->
                    val isSelected = selectedNode?.id == node.id
                    val serverLatencyEstimate = node.latencyMs.takeIf { it > 0 }
                    val estimateColor = CyberTextDim
                    PanelCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectNode(node) },
                        highlightBorder = if (isSelected) CyberCyan else CyberPanelBorder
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
                                    serverLatencyEstimate?.let { "≈$it мс" } ?: "—",
                                    color = estimateColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    if (serverLatencyEstimate != null) "Оценка сервера" else "Нет оценки",
                                    color = CyberTextDim,
                                    fontSize = 8.5.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                when {
                                    isSelected -> Text(
                                        "Выбран",
                                        color = CyberCyan,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    node.id == fastestNode?.id -> Text(
                                        "Лучшая оценка",
                                        color = CyberEmeraldBright,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    node.id == manifest?.recommendedNodeId -> Text(
                                        "Рекомендуем",
                                        color = CyberEmeraldBright,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            val isFavorite = node.id in favoriteNodeIds
                            IconButton(
                                onClick = { onToggleFavorite(node.id) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Text(
                                    if (isFavorite) "★" else "☆",
                                    color = if (isFavorite) CyberAmber else CyberTextMuted,
                                    fontSize = 21.sp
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
    activeServerLabel: String = "",
    activeTransportLabel: String = "",
    isSyncing: Boolean,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onActivateSub: () -> Unit,
    onActivateKey: (String?, String) -> Unit,
    onConnectLiveCloudDemo: () -> Unit,
    onResetDevices: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    // Only worth showing when the build ships no server of its own. With a baked default
    // (a normal customer build) the field would just be one more thing to misunderstand.
    var showAdvanced by remember { mutableStateOf(controlPlaneUrl.isBlank()) }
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
        // Persist immediately: activating can fail (server unreachable, bad key) and the
        // typed value must survive that failure.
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
        // Full customer dossier: plan, remaining time, traffic, devices, IP, server, key.
        // This is the single place that answers "what exactly do I have?".
        CustomerFactsCard(
            manifest = manifest,
            planName = manifest?.planName.orEmpty(),
            isTrial = manifest?.planIsTrial == true,
            serverLabel = activeServerLabel,
            transportLabel = activeTransportLabel,
            modifier = Modifier.fillMaxWidth(),
            onCopyIp = {
                val ip = manifest?.assignedIp.orEmpty()
                if (ip.isNotBlank()) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("AstraVPN IP", ip))
                }
            },
            onResetDevices = onResetDevices,
            resetEnabled = !isSyncing
        )


        // One-field customer login: key from the bot, or QR, or manual server
        PanelCard(modifier = Modifier.fillMaxWidth()) {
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
                // Keys are lowercase ASCII (sub_…): turn off autocorrect/autocapitalisation so
                // Android never rewrites or "helpfully" fixes what was typed, and never turn
                // the field into a password box that hides where the error is.
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrect = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done
                ),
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
                    text = if (showAdvanced) "Скрыть адрес сервера" else "Другой сервер вручную",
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
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Обычно менять не нужно: адрес подставляется сам из ключа или из сборки.",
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
                        "🌐 Подключить GitHub демо-сервер",
                        color = CyberEmeraldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Settings moved to its own screen (gear in the top bar) so the switches, transport
        // picker and key fields live in one place instead of being split across tabs.
        PanelCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF111A2E))
                    .clickable(onClick = onOpenSettings)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AstraIcon(AstraIconKind.GEAR, iconSize = 15.dp, tint = CyberCyan)
                    Spacer(modifier = Modifier.width(9.dp))
                    Column {
                        Text(
                            "Все настройки",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            "Транспорт, Kill Switch, автозапуск, обход, ключ, сервер",
                            color = CyberTextMuted,
                            fontSize = 11.sp
                        )
                    }
                }
                AstraIcon(AstraIconKind.CHEVRON_RIGHT, iconSize = 13.dp, tint = CyberTextDim)
            }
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
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 28.dp,
                shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
                clip = false,
                ambientColor = CyberCyan.copy(alpha = 0.25f),
                spotColor = CyberCyan.copy(alpha = 0.45f)
            )
            .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF0C1628), Color(0xFF070C18))))
            .drawWithContent {
                drawContent()
                // hairline highlight along the top edge
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.20f),
                            Color.Transparent
                        )
                    ),
                    start = Offset(0f, 1f),
                    end = Offset(size.width, 1f),
                    strokeWidth = 1.dp.toPx()
                )
            }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BottomTab.entries.forEach { tab ->
                val selected = currentTab == tab
                val accent = if (selected) CyberCyan else CyberTextMuted
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (selected) {
                                Brush.verticalGradient(listOf(CyberCyan.copy(alpha = 0.16f), Color.Transparent))
                            } else {
                                Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
                            }
                        )
                        .heightIn(min = 48.dp)
                        .pressable(
                            scaleDown = 0.94f,
                            accessibilityLabel = "Вкладка ${tab.title}",
                            accessibilityStateDescription = if (selected) "Выбрана" else "Не выбрана",
                            onClick = { onSelectTab(tab) }
                        )
                        .padding(vertical = 6.dp)
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        AstraIcon(
                            kind = tab.icon,
                            iconSize = 20.dp,
                            tint = accent,
                            strokeWidth = if (selected) 2.2.dp else 1.8.dp
                        )
                        val badge = when (tab) {
                            BottomTab.LOCATIONS -> locationsCount
                            else -> 0
                        }
                        if (badge > 0) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .offset(x = 8.dp, y = (-5).dp)
                                    .clip(CircleShape)
                                    .background(if (selected) CyberCyan else CyberSurfaceRaised)
                                    .border(1.dp, Color(0x33FFFFFF), CircleShape)
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = "$badge",
                                    color = if (selected) Color(0xFF041019) else CyberCyan,
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1
                                )
                            }
                        }
                        if (tab == BottomTab.PROFILE && hasSubscription) {
                            AstraIcon(
                                kind = AstraIconKind.CHECK,
                                iconSize = 8.dp,
                                tint = CyberEmeraldBright,
                                strokeWidth = 3.dp,
                                modifier = Modifier.offset(x = 9.dp, y = (-6).dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = tab.title,
                        color = accent,
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    // selection indicator
                    Box(
                        modifier = Modifier
                            .width(if (selected) 16.dp else 0.dp)
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (selected) CyberCyan else Color.Transparent)
                    )
                }
            }
        }
    }
}

private fun startVpnService(
    context: Context,
    astraUri: String,
    transportMode: String,
    killSwitch: Boolean,
    excludedApps: Set<String>,
    splitAllowlist: Boolean = false
) {
    val clientPrefs = runCatching { ClientPreferences(context) }.getOrNull()
    if (clientPrefs != null && clientPrefs.initLabServer() == "github" && clientPrefs.githubDemoWssBlocked) {
        DiagnosticLog.record(context, "vpn.start.blocked", "reason" to "github_wss_preflight_failed")
        return
    }
    // The stealth WebSocket endpoint comes from the signed manifest. Read it here so every
    // entry point (main button, node picker, auto-reconnect, quick tile) gets it for free.
    val wsEndpoint = clientPrefs?.cachedWsEndpoint.orEmpty()
    DiagnosticLog.record(
        context,
        "vpn.service.start_requested",
        "transport" to transportMode,
        "kill_switch" to killSwitch,
        "split_app_count" to excludedApps.size,
        "ws_endpoint_configured" to wsEndpoint.isNotBlank(),
        "ws_host" to if (wsEndpoint.isNotBlank()) DiagnosticLog.host(wsEndpoint) else "none"
    )
    val intent = Intent(context, AstraVpnService::class.java).apply {
        action = AstraVpnService.ACTION_CONNECT
        putExtra(AstraVpnService.EXTRA_ASTRA_URI, astraUri)
        putExtra(AstraVpnService.EXTRA_TRANSPORT_MODE, transportMode)
        putExtra(AstraVpnService.EXTRA_WS_ENDPOINT, wsEndpoint)
        putExtra(AstraVpnService.EXTRA_KILL_SWITCH, killSwitch)
        putStringArrayListExtra(AstraVpnService.EXTRA_SPLIT_APPS, ArrayList(excludedApps))
        putExtra(AstraVpnService.EXTRA_SPLIT_ALLOWLIST, splitAllowlist)
    }
    context.startForegroundService(intent)
}

/**
 * Single settings screen, opened from the gear in the top bar.
 *
 * Previously the switches lived in Profile, the transport picker on the Tunnel tab and the key
 * fields in Profile, so changing "how the app behaves" meant hunting across three tabs.
 */
@Composable
private fun SettingsScreen(
    controlPlaneUrl: String,
    subToken: String,
    currentDeviceName: String,
    manifest: SubscriptionManifest?,
    availableUpdate: AppUpdateMetadata?,
    updateProgressPct: Int?,
    updateCheckStatus: String,
    connectionDiagnosticsRunning: Boolean,
    diceAnimationEnabled: Boolean,
    killSwitchEnabled: Boolean,
    autoStartEnabled: Boolean,
    excludedAppsCount: Int,
    transportMode: String,
    isSyncing: Boolean,
    onClose: () -> Unit,
    onOpenConnectionInfo: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onInstallUpdate: () -> Unit,
    onToggleDiceAnimation: (Boolean) -> Unit,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onScanQr: () -> Unit,
    onActivateSub: () -> Unit,
    onResetDevices: () -> Unit,
    onToggleKillSwitch: (Boolean) -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onOpenSplitApps: () -> Unit,
    onChangeTransport: (String) -> Unit,
    onOpenSupport: () -> Unit,
    onOpenRenew: () -> Unit,
    onOpenLegal: () -> Unit,
    onShareDiagnostics: () -> Unit,
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    var showManualServer by remember { mutableStateOf(controlPlaneUrl.isNotBlank()) }
    var settingsSearch by remember { mutableStateOf("") }

    fun matchesSettingsSection(vararg terms: String): Boolean {
        val query = settingsSearch.trim()
        return query.isBlank() || terms.any { it.contains(query, ignoreCase = true) }
    }

    val showConnectionSection = matchesSettingsSection(
        "Соединение", "vpn", "впн", "режим транспорта", "авто", "udp", "tls", "kill switch", "автозапуск"
    )
    val showRoutingSection = matchesSettingsSection(
        "Маршрутизация", "обход блокировок", "раздельный туннель", "приложения", "банки"
    )
    val showSubscriptionSection = matchesSettingsSection(
        "Подписка", "ключ доступа", "активировать", "устройства", "qr-код", "тариф"
    )
    val showServerSection = matchesSettingsSection(
        "Сервер", "адрес сервера", "ручной ввод", "устройство", "локация"
    )
    val showMotionSection = BuildConfig.IS_COMMERCIAL && matchesSettingsSection(
        "Вид и движение", "анимация", "кубик", "вращение", "движение"
    )
    val showUpdateSection = matchesSettingsSection(
        "Обновление", "обновить", "проверить версию", "версия", "apk", "скачать", "установлена", "актуальная"
    )
    val showHelpSection = matchesSettingsSection(
        "Помощь", "диагностика", "проверить соединение", "поддержка", "продлить", "документы", "журнал", "выйти"
    )
    val hasMatchingSection = showConnectionSection || showRoutingSection || showSubscriptionSection ||
        showServerSection || showMotionSection || showUpdateSection || showHelpSection

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(CyberBgTop, CyberBgBottom)))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AstraIcon(AstraIconKind.GEAR, iconSize = 18.dp, tint = CyberCyan)
                Spacer(modifier = Modifier.width(9.dp))
                Text("Настройки", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = onClose) {
                Text("Готово", color = CyberCyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }

        OutlinedTextField(
            value = settingsSearch,
            onValueChange = { settingsSearch = it },
            label = { Text("Поиск по настройкам", fontSize = 12.sp) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            modifier = Modifier.fillMaxWidth()
        )

        if (settingsSearch.isNotBlank() && !hasMatchingSection) {
            PanelCard(modifier = Modifier.fillMaxWidth()) {
                Text("Ничего не найдено", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Попробуйте: сервер, ключ, обновление или диагностика.", color = CyberTextMuted, fontSize = 12.sp)
            }
        }

        if (showConnectionSection) {
            SettingsSectionTitle("СОЕДИНЕНИЕ")
        PanelCard(modifier = Modifier.fillMaxWidth()) {
            Text("Режим транспорта", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "«Авто»: UDP → TLS → WebSocket, если сеть режет предыдущий канал (до ~17 с)",
                color = CyberTextMuted,
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    Triple("auto", "Авто", AstraIconKind.BOLT),
                    Triple("udp", "Быстрый", AstraIconKind.GAUGE),
                    Triple("tls", "Обход", AstraIconKind.SHIELD)
                ).forEach { (mode, label, icon) ->
                    val active = transportMode == mode
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(
                                if (active) Brush.horizontalGradient(listOf(Color(0xFF0E7490), Color(0xFF0284C7)))
                                else Brush.horizontalGradient(listOf(Color(0xFF111A2E), Color(0xFF111A2E)))
                            )
                            .heightIn(min = 48.dp)
                            .pressable(
                                scaleDown = 0.95f,
                                accessibilityLabel = "Режим соединения: $label",
                                accessibilityStateDescription = if (active) "Выбран" else "Не выбран",
                                onClick = { onChangeTransport(mode) }
                            )
                            .padding(vertical = 9.dp)
                    ) {
                        AstraIcon(icon, iconSize = 12.dp, tint = if (active) Color.White else CyberTextMuted)
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            label,
                            color = if (active) Color.White else CyberTextMuted,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.ExtraBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }

        PanelCard(modifier = Modifier.fillMaxWidth()) {
            SettingsSwitchRow(
                title = "Kill Switch и автореконнект",
                subtitle = "Защита от утечки IP и переключение Wi-Fi ↔ LTE",
                checked = killSwitchEnabled,
                accent = CyberEmeraldBright,
                onChange = onToggleKillSwitch
            )
            Spacer(modifier = Modifier.height(10.dp))
            SettingsSwitchRow(
                title = "Автозапуск и плитка в шторке",
                subtitle = "Поднимать VPN при включении телефона",
                checked = autoStartEnabled,
                accent = CyberCyan,
                onChange = onToggleAutoStart
            )
        }

        }

        if (showRoutingSection) {
            SettingsSectionTitle("МАРШРУТИЗАЦИЯ")
        SettingsNavRow(
            title = "Обход блокировок",
            subtitle = "Банки, Госуслуги, такси и маркетплейсы — напрямую",
            value = "$excludedAppsCount прил.",
            onClick = onOpenSplitApps
        )

        }

        if (showSubscriptionSection) {
            SettingsSectionTitle("ПОДПИСКА")
        PanelCard(modifier = Modifier.fillMaxWidth()) {
            Text("Ключ доступа", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "Ключ приходит от Telegram-бота вместе со ссылкой на подключение",
                color = CyberTextMuted,
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = subToken,
                onValueChange = onTokenChange,
                label = { Text("Ключ доступа или ссылка", fontSize = 12.sp) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrect = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        val text = readClipboardText(context)
                        if (!text.isNullOrBlank()) onTokenChange(text.trim())
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("📋 Вставить", color = CyberCyan, fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onScanQr,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    Text("📷 QR-код", color = CyberCyan, fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = onActivateSub,
                enabled = !isSyncing,
                colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                shape = RoundedCornerShape(13.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (isSyncing) "Активация…" else "Активировать подписку",
                    color = Color(0xFF04121B),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
            if (manifest != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Устройства: ${manifest.devicesUsed} из ${manifest.maxDevices}",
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

        }

        if (showUpdateSection) {
            SettingsSectionTitle("ОБНОВЛЕНИЕ")
                PanelCard(modifier = Modifier.fillMaxWidth()) {
                    Text("Обновление приложения", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Установлена версия ${BuildConfig.VERSION_NAME} · код ${BuildConfig.VERSION_CODE}",
                        color = CyberTextMuted,
                        fontSize = 11.sp
                    )
                    Text(
                        availableUpdate?.let { "Доступна ${it.latestVersionName} · код ${it.latestVersionCode}" }
                            ?: updateCheckStatus,
                        color = if (availableUpdate != null) CyberEmeraldBright else CyberTextMuted,
                        fontSize = 12.sp
                    )
                    if (updateProgressPct != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = ((updateProgressPct ?: 0) / 100f).coerceIn(0f, 1f),
                            modifier = Modifier.fillMaxWidth(),
                            color = CyberCyan,
                            trackColor = CyberPanelSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = onCheckForUpdates,
                            enabled = !isSyncing && updateProgressPct == null,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isSyncing) "Проверяем…" else "Проверить", color = CyberCyan, fontSize = 12.sp)
                        }
                        if (availableUpdate != null) {
                            Button(
                                onClick = onInstallUpdate,
                                enabled = updateProgressPct == null,
                                colors = ButtonDefaults.buttonColors(containerColor = CyberCyan),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    if (updateProgressPct != null) "${updateProgressPct}%" else "Обновить",
                                    color = Color(0xFF041019),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

        if (showMotionSection) {
            SettingsSectionTitle("ВИД И ДВИЖЕНИЕ")
            PanelCard(modifier = Modifier.fillMaxWidth()) {
                SettingsSwitchRow(
                    title = "Анимация кубика",
                    subtitle = "Вращение выключается, VPN по нажатию включается сразу",
                    checked = diceAnimationEnabled,
                    accent = CyberCyan,
                    onChange = onToggleDiceAnimation
                )
            }
        }

        if (showServerSection) {
            SettingsSectionTitle("СЕРВЕР")
        PanelCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showManualServer = !showManualServer },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (showManualServer) "Скрыть ручной ввод" else "Указать сервер вручную",
                    color = CyberCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                AstraIcon(
                    if (showManualServer) AstraIconKind.CHECK else AstraIconKind.CHEVRON_RIGHT,
                    iconSize = 13.dp,
                    tint = CyberCyan
                )
            }
            if (showManualServer) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = controlPlaneUrl,
                    onValueChange = onUrlChange,
                    label = { Text("Адрес сервера", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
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

        if (showHelpSection) {
            SettingsSectionTitle("ПОМОЩЬ")
            PanelCard(modifier = Modifier.fillMaxWidth()) {
                SettingsNavRow(
                    title = "Состояние соединения",
                    subtitle = "VPN-туннель, сервер управления, подписка и RTT — отдельно",
                    value = when {
                        connectionDiagnosticsRunning -> "Проверяем…"
                        isSyncing -> "Синхронизация…"
                        else -> "Открыть"
                    },
                    enabled = true,
                    onClick = onOpenConnectionInfo
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsNavRow(
                    title = "Поддержка",
                    subtitle = "Написать нам в Telegram",
                    onClick = onOpenSupport
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsNavRow(
                    title = "Продлить подписку",
                    subtitle = "Оплата и смена тарифа",
                    onClick = onOpenRenew
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsNavRow(
                    title = "Документы",
                    subtitle = "Политика конфиденциальности и оферта",
                    onClick = onOpenLegal
                )
                Spacer(modifier = Modifier.height(8.dp))
                SettingsNavRow(
                    title = "Отправить журнал диагностики",
                    subtitle = "Поделиться этапами входа и VPN-подключения; секреты исключаются",
                    onClick = onShareDiagnostics
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onLogout,
                    shape = RoundedCornerShape(13.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Выйти из аккаунта",
                        color = Color(0xFFFCA5A5),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
    }
}

@Composable
private fun SettingsSectionTitle(text: String) {
    Text(
        text = text,
        color = CyberTextMuted,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 4.dp, start = 4.dp)
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
            Text(subtitle, color = CyberTextMuted, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF050811),
                checkedTrackColor = accent
            )
        )
    }
}

@Composable
private fun SettingsNavRow(
    title: String,
    subtitle: String,
    value: String = "",
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF111A2E))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
            Text(subtitle, color = CyberTextMuted, fontSize = 11.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (value.isNotBlank()) {
                Text(
                    value,
                    color = CyberCyan,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    maxLines = 1,
                    softWrap = false
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            AstraIcon(AstraIconKind.CHEVRON_RIGHT, iconSize = 13.dp, tint = CyberTextDim)
        }
    }
}
