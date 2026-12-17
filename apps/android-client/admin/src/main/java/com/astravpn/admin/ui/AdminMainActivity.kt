package com.astravpn.admin.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.astravpn.admin.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val BgDeep = Color(0xFF080B13)
private val BgCard = Color(0xFF111622)
private val BgElevated = Color(0xFF1A2230)
private val GoldPrimary = Color(0xFFF2B84B)
private val GoldLight = Color(0xFFFFDA86)
private val VioletAccent = Color(0xFFAD9AFF)
private val EmeraldOk = Color(0xFF4BD6A0)
private val CyanNeon = Color(0xFF7BD8E8)
private val CoralRed = Color(0xFFFF7384)
private val TextWhite = Color(0xFFF4F3EF)
private val TextMuted = Color(0xFF969EAE)
private val CardBorder = Color(0x20FFFFFF)

private const val ADMIN_ALERT_CHANNEL = "astravpn_admin_alerts"

class AdminMainActivity : AppCompatActivity() {

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ensureAlertChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setContent {
            AstraAdminRoot(activity = this)
        }
    }

    private fun ensureAlertChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            ADMIN_ALERT_CHANNEL,
            "AstraVPN События и Касса",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Уведомления о новых оплатах и падении серверов"
        }
        mgr.createNotificationChannel(ch)
    }

    fun canUseBiometrics(): Boolean {
        val bm = BiometricManager.from(this)
        return bm.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        ) == BiometricManager.BIOMETRIC_SUCCESS
    }

    fun promptBiometricUnlock(onSuccess: () -> Unit, onError: (String) -> Unit) {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(errString.toString())
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Вход в AstraVPN Admin")
            .setSubtitle("Подтвердите личность владельца")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(info)
    }

    fun postAdminNotification(title: String, body: String, notifId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = NotificationCompat.Builder(this, ADMIN_ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        mgr.notify(notifId, n)
    }
}

@Composable
fun AstraAdminRoot(activity: AdminMainActivity) {
    val context = LocalContext.current
    val prefs = remember { AdminPreferences(context) }
    val api = remember { AdminApiClient() }
    val scope = rememberCoroutineScope()

    var showSplash by remember { mutableStateOf(true) }
    var serverUrl by remember { mutableStateOf(prefs.serverUrl) }
    var authToken by remember { mutableStateOf(prefs.bearerToken) }
    var loggedIn by remember { mutableStateOf(prefs.serverUrl.isNotBlank() && prefs.bearerToken.isNotBlank()) }
    var biometricLocked by remember {
        mutableStateOf(loggedIn && prefs.biometricLockEnabled && activity.canUseBiometrics())
    }

    LaunchedEffect(Unit) {
        delay(1250)
        showSplash = false
        if (biometricLocked) {
            activity.promptBiometricUnlock(
                onSuccess = { biometricLocked = false },
                onError = { /* stays on unlock screen */ }
            )
        }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = GoldPrimary,
            secondary = VioletAccent,
            background = BgDeep,
            surface = BgCard,
            onPrimary = Color.Black,
            onBackground = TextWhite,
            onSurface = TextWhite
        )
    ) {
        Box(modifier = Modifier.fillMaxSize().background(BgDeep)) {
            when {
                !loggedIn -> {
                    AdminLoginScreen(
                        initialUrl = serverUrl,
                        savedProfiles = prefs.listSavedProfiles(),
                        onSelectSaved = { prof ->
                            prefs.serverUrl = prof.url
                            prefs.bearerToken = prof.token
                            serverUrl = prof.url
                            authToken = prof.token
                            loggedIn = true
                        },
                        onConnectLiveCloudDemo = { onErr, onDone ->
                            scope.launch {
                                api.discoverLiveCloudDemo()
                                    .onSuccess { (liveUrl, livePass) ->
                                        api.login(liveUrl, livePass)
                                            .onSuccess { tok ->
                                                val norm = api.normalizeBaseUrl(liveUrl)
                                                prefs.serverUrl = norm
                                                prefs.bearerToken = tok
                                                prefs.upsertProfile("Cloud Live Demo", norm, tok)
                                                serverUrl = norm
                                                authToken = tok
                                                loggedIn = true
                                                onDone()
                                            }
                                            .onFailure { e ->
                                                onErr(e.message ?: "Ошибка входа на демо-сервер")
                                                onDone()
                                            }
                                    }
                                    .onFailure { e ->
                                        onErr(e.message ?: "Не удалось найти активный облачный сервер")
                                        onDone()
                                    }
                            }
                        },
                        onLogin = { url, pass, onErr, onDone ->
                            scope.launch {
                                api.login(url, pass)
                                    .onSuccess { tok ->
                                        val norm = api.normalizeBaseUrl(url)
                                        prefs.serverUrl = norm
                                        prefs.bearerToken = tok
                                        prefs.upsertProfile(norm.removePrefix("http://").removePrefix("https://"), norm, tok)
                                        serverUrl = norm
                                        authToken = tok
                                        loggedIn = true
                                        onDone()
                                    }
                                    .onFailure { e ->
                                        onErr(e.message ?: "Ошибка подключения к серверу")
                                        onDone()
                                    }
                            }
                        }
                    )
                }

                biometricLocked -> {
                    BiometricGateScreen(
                        onUnlock = {
                            activity.promptBiometricUnlock(
                                onSuccess = { biometricLocked = false },
                                onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
                            )
                        },
                        onLogout = {
                            prefs.bearerToken = ""
                            authToken = ""
                            biometricLocked = false
                            loggedIn = false
                        }
                    )
                }

                else -> {
                    AdminMainScaffold(
                        activity = activity,
                        prefs = prefs,
                        serverUrl = serverUrl,
                        token = authToken,
                        api = api,
                        onSwitchServer = { newUrl, newTok ->
                            prefs.serverUrl = newUrl
                            prefs.bearerToken = newTok
                            serverUrl = newUrl
                            authToken = newTok
                        },
                        onAddAnotherServer = {
                            loggedIn = false
                        },
                        onLogout = {
                            prefs.bearerToken = ""
                            authToken = ""
                            loggedIn = false
                        }
                    )
                }
            }

            AnimatedVisibility(
                visible = showSplash,
                exit = fadeOut(animationSpec = tween(420))
            ) {
                AdminCrownSplash()
            }
        }
    }
}

@Composable
private fun BiometricGateScreen(onUnlock: () -> Unit, onLogout: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0A0D1C), BgDeep))),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(28.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(GoldPrimary.copy(alpha = 0.14f))
                    .border(1.5.dp, GoldPrimary, RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text("🔒", fontSize = 36.sp)
            }
            Spacer(Modifier.height(18.dp))
            Text("Пульт защищён биометрией", color = TextWhite, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Приложите палец к сканеру или используйте Face Unlock для доступа к клиентам и кассе",
                color = TextMuted,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            Button(
                onClick = onUnlock,
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) {
                Text("Разблокировать по отпечатку", fontWeight = FontWeight.ExtraBold)
            }
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onLogout) {
                Text("Сменить аккаунт / Выйти", color = CoralRed)
            }
        }
    }
}

@Composable
private fun AdminCrownSplash() {
    val inf = rememberInfiniteTransition(label = "admin_splash")
    val pulse by inf.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse"
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0B0E1D), BgDeep, Color(0xFF090612)))),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(116.dp)
                    .scale(pulse)
                    .clip(RoundedCornerShape(30.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF1A1F38), Color(0xFF0E1224))))
                    .border(2.dp, Brush.linearGradient(listOf(GoldLight, GoldPrimary, VioletAccent)), RoundedCornerShape(30.dp)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(60.dp)) {
                    val w = size.width
                    val h = size.height
                    val crown = Path().apply {
                        moveTo(w * 0.12f, h * 0.75f)
                        lineTo(w * 0.08f, h * 0.28f)
                        lineTo(w * 0.34f, h * 0.50f)
                        lineTo(w * 0.50f, h * 0.16f)
                        lineTo(w * 0.66f, h * 0.50f)
                        lineTo(w * 0.92f, h * 0.28f)
                        lineTo(w * 0.88f, h * 0.75f)
                        close()
                    }
                    drawPath(crown, brush = Brush.verticalGradient(listOf(GoldLight, GoldPrimary)))
                }
            }
            Spacer(Modifier.height(22.dp))
            Text("ASTRA COMMANDER", color = TextWhite, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "ADMIN PRO v${AdminApkUpdater.ADMIN_VERSION_NAME} • CRM • CLUSTER",
                color = GoldPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.2.sp
            )
        }
    }
}

@Composable
private fun AdminLoginScreen(
    initialUrl: String,
    savedProfiles: List<SavedServerProfile>,
    onSelectSaved: (SavedServerProfile) -> Unit,
    onConnectLiveCloudDemo: ((String) -> Unit, () -> Unit) -> Unit,
    onLogin: (String, String, (String) -> Unit, () -> Unit) -> Unit
) {
    var url by remember { mutableStateOf(initialUrl.ifBlank { "http://" }) }
    var password by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .clip(RoundedCornerShape(26.dp))
                .background(BgCard)
                .border(1.dp, CardBorder, RoundedCornerShape(26.dp))
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                if (com.astravpn.admin.BuildConfig.IS_COMMERCIAL) "👑 AstraVPN Admin"
                else "👑 AstraVPN Admin Lab",
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                color = GoldLight,
                maxLines = 1,
                softWrap = false
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Мобильный пульт владельца. Веб-версия по этому же адресу остаётся доступной из любого браузера.",
                fontSize = 13.sp,
                color = TextMuted,
                textAlign = TextAlign.Center
            )

            if (savedProfiles.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text("Быстрый вход на сохранённый сервер:", color = GoldPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                savedProfiles.forEach { prof ->
                    Surface(
                        color = BgElevated,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clickable { onSelectSaved(prof) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(prof.label, color = TextWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(prof.url, color = TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text("Войти →", color = GoldPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it; errorText = "" },
                label = { Text("Адрес сервера (IP:8080 или https://домен)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it; errorText = "" },
                label = { Text("Пароль администратора") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            if (errorText.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(errorText, color = CoralRed, fontSize = 13.sp)
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = {
                    if (url.isBlank()) {
                        errorText = "Введите адрес вашего VPS-сервера"
                        return@Button
                    }
                    loading = true
                    errorText = ""
                    onLogin(url, password, { err -> errorText = err }, { loading = false })
                },
                enabled = !loading,
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                Text(
                    if (loading) "Подключение..." else "Войти в панель управления",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }

            if (!com.astravpn.admin.BuildConfig.IS_COMMERCIAL) {
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    loading = true
                    errorText = ""
                    onConnectLiveCloudDemo({ err -> errorText = err }, { loading = false })
                },
                enabled = !loading,
                colors = ButtonDefaults.buttonColors(containerColor = CyanNeon, contentColor = Color.Black),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            ) {
                Text(
                    "🌐 Демо-режим (Живой Облачный Сервер)",
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 13.sp
                )
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    loading = true
                    errorText = ""
                    onLogin(LocalDemoAdminBackend.DEMO_URL, "demo", { err -> errorText = err }, { loading = false })
                },
                enabled = !loading,
                border = BorderStroke(1.dp, EmeraldOk.copy(alpha = 0.55f)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().height(44.dp)
            ) {
                Text(
                    "⚡ Автономный офлайн-стенд на телефоне",
                    color = EmeraldOk,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp
                )
            }
            } else {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Введите адрес вашего VPS и пароль администратора. Эта же панель доступна в браузере по тому же адресу.",
                    fontSize = 11.sp,
                    color = TextMuted,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun AdminMainScaffold(
    activity: AdminMainActivity,
    prefs: AdminPreferences,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onSwitchServer: (String, String) -> Unit,
    onAddAnotherServer: () -> Unit,
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentTab by remember { mutableIntStateOf(0) }
    var overview by remember { mutableStateOf<AdminOverview?>(null) }
    var peers by remember { mutableStateOf<List<AdminPeerItem>>(emptyList()) }
    var nodes by remember { mutableStateOf<List<AdminNodeItem>>(emptyList()) }
    var orders by remember { mutableStateOf<List<AdminOrderItem>>(emptyList()) }
    var promos by remember { mutableStateOf<List<AdminPromoItem>>(emptyList()) }
    var broadcasts by remember { mutableStateOf<List<AdminBroadcastItem>>(emptyList()) }
    var syncError by remember { mutableStateOf("") }

    // Live cluster speed graph history (Mbps RX + TX)
    var rxRateHistory by remember { mutableStateOf(List(24) { 0f }) }
    var txRateHistory by remember { mutableStateOf(List(24) { 0f }) }
    var prevEngineRx by remember { mutableLongStateOf(-1L) }
    var prevEngineTx by remember { mutableLongStateOf(-1L) }

    // Background Push Alert state tracking (paid orders & offline nodes)
    var knownPaidOrderIds by remember { mutableStateOf<Set<String>?>(null) }
    var alertedOfflineNodeIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Self-updater state
    var availableUpdate by remember { mutableStateOf<AdminAppUpdateInfo?>(null) }
    var updatingApk by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }

    // Server switcher menu
    var showServerPicker by remember { mutableStateOf(false) }

    fun refreshAll() {
        scope.launch {
            api.fetchOverview(serverUrl, token)
                .onSuccess { ov ->
                    if (prevEngineRx >= 0L) {
                        val dRx = (ov.engineRxBytes - prevEngineRx).coerceAtLeast(0L)
                        val dTx = (ov.engineTxBytes - prevEngineTx).coerceAtLeast(0L)
                        // 3s interval -> bits/sec -> Mbps
                        val rxMbps = (dRx * 8f) / (3f * 1_000_000f)
                        val txMbps = (dTx * 8f) / (3f * 1_000_000f)
                        rxRateHistory = (rxRateHistory.drop(1) + rxMbps)
                        txRateHistory = (txRateHistory.drop(1) + txMbps)
                    }
                    prevEngineRx = ov.engineRxBytes
                    prevEngineTx = ov.engineTxBytes
                    overview = ov
                    syncError = ""
                    prefs.upsertProfile(ov.serverName, serverUrl, token)
                }
                .onFailure { e ->
                    syncError = e.message ?: "Нет связи с сервером"
                    if (syncError.contains("401") || syncError.contains("authentication", true)) {
                        onLogout()
                    }
                }

            api.fetchPeers(serverUrl, token).onSuccess { peers = it }

            api.fetchNodes(serverUrl, token).onSuccess { list ->
                nodes = list
                if (prefs.pushAlertsEnabled) {
                    list.forEach { n ->
                        if (n.status != "online" && !n.isLocal && !alertedOfflineNodeIds.contains(n.id)) {
                            alertedOfflineNodeIds = alertedOfflineNodeIds + n.id
                            activity.postAdminNotification(
                                "🚨 Узел недоступен: ${n.name}",
                                "Нода ${n.endpoint} перестала отвечать (${n.status})",
                                n.id.hashCode()
                            )
                        } else if (n.status == "online" && alertedOfflineNodeIds.contains(n.id)) {
                            alertedOfflineNodeIds = alertedOfflineNodeIds - n.id
                        }
                    }
                }
            }

            api.fetchOrders(serverUrl, token).onSuccess { list ->
                orders = list
                val paidNow = list.filter { it.status == "paid" }.map { it.id }.toSet()
                val prev = knownPaidOrderIds
                if (prev != null && prefs.pushAlertsEnabled) {
                    val freshPaid = list.filter { it.status == "paid" && !prev.contains(it.id) }
                    freshPaid.forEach { ord ->
                        val who = if (ord.telegramUsername.isNotBlank()) "@${ord.telegramUsername}" else "TG#${ord.telegramUserId}"
                        activity.postAdminNotification(
                            "💰 Новая оплата: +${ord.amount} ${ord.currency}",
                            "${ord.planName} от $who",
                            ord.id.hashCode()
                        )
                    }
                }
                knownPaidOrderIds = paidNow
            }

            api.fetchPromos(serverUrl, token).onSuccess { promos = it }
            api.fetchBroadcasts(serverUrl, token).onSuccess { broadcasts = it }
        }
    }

    LaunchedEffect(serverUrl, token) {
        availableUpdate = AdminApkUpdater.checkAdminUpdate(serverUrl)
        while (true) {
            refreshAll()
            delay(3000)
        }
    }

    Scaffold(
        containerColor = BgDeep,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0A0E1C))
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { showServerPicker = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Brush.linearGradient(listOf(GoldLight, GoldPrimary)))
                                .border(1.dp, GoldLight.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("♛", color = Color(0xFF17130A), fontSize = 21.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (com.astravpn.admin.BuildConfig.IS_COMMERCIAL) "AstraVPN Admin" else "AstraVPN Admin Lab",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 15.sp,
                                color = GoldLight,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(when {
                                            syncError.isNotBlank() -> CoralRed
                                            overview != null -> EmeraldOk
                                            else -> GoldPrimary
                                        })
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    if (syncError.isNotBlank()) syncError
                                    else "${overview?.serverName ?: serverUrl} · v${AdminApkUpdater.ADMIN_VERSION_NAME}",
                                    fontSize = 11.sp,
                                    color = if (syncError.isNotBlank()) CoralRed else TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text("▾", color = GoldPrimary, fontSize = 12.sp, modifier = Modifier.padding(start = 3.dp))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (LocalDemoAdminBackend.isDemoUrl(serverUrl)) {
                                    Toast.makeText(
                                        context,
                                        "В Демо-режиме сервер встроен в телефон. На боевом VPS эта кнопка открывает веб-админку!",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    runCatching {
                                        val webUrl = api.normalizeBaseUrl(serverUrl)
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)))
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            border = BorderStroke(1.dp, CardBorder),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text("🌐 Веб", color = GoldLight, fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = onLogout,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text("Выйти", color = CoralRed, fontSize = 12.sp)
                        }
                    }
                }

                // Self-Update Banner inside Admin APK
                if (availableUpdate != null) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = GoldPrimary.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, GoldPrimary)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Доступен Admin APK v${availableUpdate!!.latestVersionName}",
                                    color = GoldLight,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                                Text(
                                    if (updatingApk) "Скачивание обновления: $updateProgress%" else "Обновление в 1 касание без браузера",
                                    color = TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                            Button(
                                onClick = {
                                    if (!updatingApk) {
                                        updatingApk = true
                                        scope.launch {
                                            AdminApkUpdater.downloadAndInstallAdminApk(
                                                context,
                                                availableUpdate!!.apkDownloadUrl
                                            ) { p -> updateProgress = p }
                                                .onFailure { e ->
                                                    Toast.makeText(context, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
                                                }
                                            updatingApk = false
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text(if (updatingApk) "$updateProgress%" else "Обновить", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF0A0E1C)) {
                val tabs = listOf(
                    "Обзор" to "▦",
                    "Клиенты" to "♙",
                    "Узлы" to "◎",
                    "Касса" to "₽",
                    "Опции" to "⚙"
                )
                tabs.forEachIndexed { idx, (title, icon) ->
                    NavigationBarItem(
                        selected = currentTab == idx,
                        onClick = { currentTab = idx },
                        icon = { Text(icon, fontSize = 18.sp) },
                        label = { Text(title, fontSize = 11.sp, maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Color.Black,
                            selectedTextColor = GoldLight,
                            indicatorColor = GoldPrimary,
                            unselectedIconColor = TextMuted,
                            unselectedTextColor = TextMuted
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (currentTab) {
                0 -> AdminDashboard(
                    overview = overview,
                    nodes = nodes,
                    rxHistory = rxRateHistory,
                    txHistory = txRateHistory,
                    syncError = syncError,
                    serverUrl = serverUrl,
                    token = token,
                    api = api
                )
                1 -> PeersCrmTab(
                    peers = peers,
                    serverUrl = serverUrl,
                    token = token,
                    api = api,
                    onRefresh = ::refreshAll
                )
                2 -> NodesTab(
                    nodes = nodes,
                    serverUrl = serverUrl,
                    token = token,
                    api = api,
                    onRefresh = ::refreshAll
                )
                3 -> MarketingBillingTab(
                    orders = orders,
                    promos = promos,
                    broadcasts = broadcasts,
                    revenueRub = overview?.totalRevenueRub ?: 0.0,
                    serverUrl = serverUrl,
                    token = token,
                    api = api,
                    onRefresh = ::refreshAll
                )
                4 -> SecurityBackupTab(
                    activity = activity,
                    prefs = prefs,
                    serverUrl = serverUrl,
                    token = token,
                    api = api,
                    onCheckUpdate = {
                        scope.launch {
                            val upd = AdminApkUpdater.checkAdminUpdate(serverUrl)
                            availableUpdate = upd
                            if (upd == null) {
                                Toast.makeText(context, "У вас установлена последняя версия v${AdminApkUpdater.ADMIN_VERSION_NAME}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
            }
        }
    }

    if (showServerPicker) {
        val saved = prefs.listSavedProfiles()
        AlertDialog(
            onDismissRequest = { showServerPicker = false },
            containerColor = BgCard,
            title = { Text("Переключение серверов", color = GoldLight, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    saved.forEach { prof ->
                        val active = prof.url.equals(serverUrl, ignoreCase = true)
                        Surface(
                            color = if (active) GoldPrimary.copy(alpha = 0.18f) else BgElevated,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, if (active) GoldPrimary else Color.Transparent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSwitchServer(prof.url, prof.token)
                                    showServerPicker = false
                                }
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text(prof.label, color = TextWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(prof.url, color = TextMuted, fontSize = 11.sp)
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            showServerPicker = false
                            onAddAnotherServer()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("+ Подключить ещё один VPS", color = GoldPrimary)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showServerPicker = false }) { Text("Закрыть") }
            }
        )
    }
}

@Composable
private fun PeersCrmTab(
    peers: List<AdminPeerItem>,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var searchQuery by remember { mutableStateOf("") }
    var filterMode by remember { mutableIntStateOf(0) } // 0=All, 1=Online, 2=Blocked/Expired, 3=FullDevices

    var showCreateDialog by remember { mutableStateOf(false) }
    var exportModal by remember { mutableStateOf<Pair<AdminPeerItem, AdminPeerConfigExport>?>(null) }
    var crmSelectedPeer by remember { mutableStateOf<AdminPeerItem?>(null) }

    val filteredPeers = remember(peers, searchQuery, filterMode) {
        peers.filter { p ->
            val q = searchQuery.trim().lowercase()
            val matchesQuery = q.isEmpty() ||
                p.name.lowercase().contains(q) ||
                p.note.lowercase().contains(q) ||
                p.assignedIp.contains(q) ||
                p.subscriptionToken.lowercase().contains(q)

            val matchesFilter = when (filterMode) {
                1 -> p.online
                2 -> !p.enabled || !p.allowed
                3 -> p.devicesUsed >= p.maxDevices
                else -> true
            }
            matchesQuery && matchesFilter
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Search + Create Bar
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Поиск по имени, IP, заметке...", fontSize = 13.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { showCreateDialog = true },
                    colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.height(54.dp)
                ) {
                    Text("+ Ключ", fontWeight = FontWeight.ExtraBold)
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState())
            ) {
                val filters = listOf(
                    "Все (${peers.size})",
                    "Онлайн (${peers.count { it.online }})",
                    "Блок/Истёк (${peers.count { !it.enabled || !it.allowed }})",
                    "Лимит устр. (${peers.count { it.devicesUsed >= it.maxDevices }})"
                )
                filters.forEachIndexed { idx, label ->
                    FilterChip(
                        selected = filterMode == idx,
                        onClick = { filterMode = idx },
                        label = { Text(label, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = GoldPrimary,
                            selectedLabelColor = Color.Black
                        )
                    )
                }
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(filteredPeers, key = { it.id }) { p ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(BgCard)
                        .border(1.dp, if (p.online) EmeraldOk.copy(alpha = 0.55f) else CardBorder, RoundedCornerShape(18.dp))
                        .clickable { crmSelectedPeer = p }
                        .padding(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(if (p.online) EmeraldOk else if (p.enabled && p.allowed) GoldPrimary else CoralRed)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(p.name, fontWeight = FontWeight.Bold, color = TextWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(
                            "${p.devicesUsed}/${p.maxDevices} 📱 • ${p.assignedIp}",
                            fontSize = 12.sp,
                            color = if (p.devicesUsed >= p.maxDevices) GoldPrimary else TextMuted
                        )
                    }

                    if (p.note.isNotBlank()) {
                        Text(p.note, fontSize = 12.sp, color = TextMuted, modifier = Modifier.padding(top = 3.dp))
                    }

                    Spacer(Modifier.height(5.dp))
                    val quotaTxt = if (p.trafficLimitGb > 0) " / ${p.trafficLimitGb.toInt()} ГБ" else " (Безлимит)"
                    val expTxt = formatExpiryShort(p.expiresAt)
                    Text(
                        "Трафик: ${formatBytes(p.bytesRx + p.bytesTx)}$quotaTxt • Срок: $expTxt",
                        fontSize = 12.sp,
                        color = if (!p.allowed) CoralRed else TextMuted
                    )

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                scope.launch {
                                    api.exportPeerConfig(serverUrl, token, p.id)
                                        .onSuccess { exp -> exportModal = p to exp }
                                        .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show() }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text("QR / Ключ", fontSize = 12.sp, fontWeight = FontWeight.Bold) }

                        OutlinedButton(
                            onClick = { crmSelectedPeer = p },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) { Text("⚙ Продлить / CRM", fontSize = 12.sp, color = GoldLight) }

                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    api.togglePeerEnabled(serverUrl, token, p.id, !p.enabled)
                                    onRefresh()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(if (p.enabled) "Стоп" else "Вкл", fontSize = 12.sp, color = if (p.enabled) CoralRed else EmeraldOk)
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreatePeerDialog(
            onDismiss = { showCreateDialog = false },
            onCreate = { name, days, quota, maxDevs, note ->
                scope.launch {
                    api.createPeer(serverUrl, token, name, days, quota, maxDevs, note)
                        .onSuccess { created ->
                            showCreateDialog = false
                            onRefresh()
                            api.exportPeerConfig(serverUrl, token, created.id)
                                .onSuccess { exp -> exportModal = created to exp }
                        }
                        .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                }
            }
        )
    }

    crmSelectedPeer?.let { target ->
        // Keep synced with latest peer list if refreshed
        val freshPeer = peers.find { it.id == target.id } ?: target
        PeerCrmSheetDialog(
            peer = freshPeer,
            onDismiss = { crmSelectedPeer = null },
            onExtendDays = { days ->
                scope.launch {
                    api.updatePeerCrm(serverUrl, token, freshPeer.id, extendDays = days)
                        .onSuccess {
                            crmSelectedPeer = it
                            onRefresh()
                            Toast.makeText(context, "Подписка продлена на +$days дн.", Toast.LENGTH_SHORT).show()
                        }
                }
            },
            onMakeEternal = {
                scope.launch {
                    api.updatePeerCrm(serverUrl, token, freshPeer.id, makeUnlimitedExpiry = true)
                        .onSuccess {
                            crmSelectedPeer = it
                            onRefresh()
                            Toast.makeText(context, "Установлен бессрочный доступ", Toast.LENGTH_SHORT).show()
                        }
                }
            },
            onSaveLimits = { quotaGb, maxDevs, note, resetTraffic ->
                scope.launch {
                    api.updatePeerCrm(
                        serverUrl,
                        token,
                        freshPeer.id,
                        trafficLimitGb = quotaGb,
                        maxDevices = maxDevs,
                        note = note,
                        resetTraffic = resetTraffic
                    ).onSuccess {
                        crmSelectedPeer = it
                        onRefresh()
                        Toast.makeText(context, "Параметры клиента сохранены", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onUnbindDevice = { devId ->
                scope.launch {
                    api.resetPeerDevices(serverUrl, token, freshPeer.id, specificDeviceId = devId)
                        .onSuccess {
                            crmSelectedPeer = it
                            onRefresh()
                            Toast.makeText(context, if (devId.isEmpty()) "Все устройства отвязаны" else "Смартфон отвязан", Toast.LENGTH_SHORT).show()
                        }
                }
            },
            onDeletePeer = {
                scope.launch {
                    api.deletePeer(serverUrl, token, freshPeer.id)
                    crmSelectedPeer = null
                    onRefresh()
                }
            }
        )
    }

    exportModal?.let { (peer, exp) ->
        PeerExportQrDialog(
            peer = peer,
            export = exp,
            onDismiss = { exportModal = null }
        )
    }
}

@Composable
private fun PeerCrmSheetDialog(
    peer: AdminPeerItem,
    onDismiss: () -> Unit,
    onExtendDays: (Int) -> Unit,
    onMakeEternal: () -> Unit,
    onSaveLimits: (Double, Int, String, Boolean) -> Unit,
    onUnbindDevice: (String) -> Unit,
    onDeletePeer: () -> Unit
) {
    var quotaText by remember(peer.id) {
        mutableStateOf(if (peer.trafficLimitGb <= 0.0) "0" else peer.trafficLimitGb.toInt().toString())
    }
    var maxDevsText by remember(peer.id) { mutableStateOf(peer.maxDevices.toString()) }
    var noteText by remember(peer.id) { mutableStateOf(peer.note) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgCard,
        title = {
            Column {
                Text("CRM: ${peer.name}", color = GoldLight, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                Text("IP ${peer.assignedIp} • Срок: ${formatExpiryShort(peer.expiresAt)}", color = TextMuted, fontSize = 12.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Продление подписки в 1 тап:", color = GoldPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { onExtendDays(7) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("+7 дн", fontSize = 12.sp, color = GoldLight)
                    }
                    OutlinedButton(onClick = { onExtendDays(30) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("+1 мес", fontSize = 12.sp, color = GoldLight)
                    }
                    OutlinedButton(onClick = { onExtendDays(365) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("+1 год", fontSize = 12.sp, color = GoldLight)
                    }
                    OutlinedButton(onClick = onMakeEternal, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("Вечно", fontSize = 12.sp, color = EmeraldOk)
                    }
                }

                HorizontalDivider(color = CardBorder)
                Text("Индивидуальные лимиты и заметка:", color = GoldPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = quotaText,
                        onValueChange = { quotaText = it },
                        label = { Text("Лимит ГБ (0=∞)", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxDevsText,
                        onValueChange = { maxDevsText = it },
                        label = { Text("Макс. устр.", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Заметка (@telegram / телефон / тариф)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            onSaveLimits(
                                quotaText.toDoubleOrNull() ?: 0.0,
                                (maxDevsText.toIntOrNull() ?: 3).coerceIn(1, 50),
                                noteText,
                                false
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                        modifier = Modifier.weight(1f)
                    ) { Text("Сохранить", fontWeight = FontWeight.Bold, fontSize = 12.sp) }

                    OutlinedButton(
                        onClick = {
                            onSaveLimits(
                                quotaText.toDoubleOrNull() ?: 0.0,
                                (maxDevsText.toIntOrNull() ?: 3).coerceIn(1, 50),
                                noteText,
                                true
                            )
                        }
                    ) { Text("Обнулить ГБ", fontSize = 12.sp, color = CyanNeon) }
                }

                HorizontalDivider(color = CardBorder)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Привязанные смартфоны (${peer.devices.size}/${peer.maxDevices}):",
                        color = GoldPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    if (peer.devices.isNotEmpty()) {
                        TextButton(onClick = { onUnbindDevice("") }) {
                            Text("Сбросить все", color = CoralRed, fontSize = 11.sp)
                        }
                    }
                }
                if (peer.devices.isEmpty()) {
                    Text("Ни одно устройство ещё не подключено", color = TextMuted, fontSize = 12.sp)
                } else {
                    peer.devices.forEach { dev ->
                        Surface(color = BgElevated, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("📱 ${dev.deviceName}", color = TextWhite, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    Text(
                                        "${dev.platform} • ID ${dev.deviceId.take(8)}",
                                        color = TextMuted,
                                        fontSize = 11.sp
                                    )
                                }
                                TextButton(onClick = { onUnbindDevice(dev.deviceId) }) {
                                    Text("Отвязать", color = CoralRed, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                TextButton(onClick = onDeletePeer, modifier = Modifier.fillMaxWidth()) {
                    Text("🗑 Полностью удалить ключ клиента", color = CoralRed)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть", color = GoldLight) }
        }
    )
}

@Composable
private fun NodesTab(
    nodes: List<AdminNodeItem>,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showAddNode by remember { mutableStateOf(false) }
    var deployCmdResult by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Кластер серверов (${nodes.size})", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = TextWhite)
            Button(
                onClick = { showAddNode = true },
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("+ Добавить VPS", fontWeight = FontWeight.Bold)
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(nodes, key = { it.id }) { n ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(BgCard)
                        .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                        .padding(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${n.countryCode} • ${n.name}", fontWeight = FontWeight.Bold, color = GoldLight)
                        Text(
                            n.status.uppercase(),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (n.status == "online") EmeraldOk else GoldPrimary
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Endpoint: ${n.endpoint} • Сессий: ${n.activeSessions} • Пинг: ${n.latencyMs} мс",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { (n.loadPercent.coerceIn(0, 100)) / 100f },
                        color = if (n.loadPercent > 80) CoralRed else EmeraldOk,
                        trackColor = BgElevated,
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("Загрузка узла: ${n.loadPercent}%", color = TextMuted, fontSize = 11.sp)

                    if (!n.isLocal) {
                        Spacer(Modifier.height(6.dp))
                        TextButton(
                            onClick = {
                                scope.launch {
                                    api.deleteNode(serverUrl, token, n.id)
                                    onRefresh()
                                }
                            }
                        ) { Text("Удалить узел из кластера", color = CoralRed, fontSize = 12.sp) }
                    }
                }
            }
        }
    }

    if (showAddNode) {
        var name by remember { mutableStateOf("") }
        var cc by remember { mutableStateOf("DE") }
        var endpoint by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddNode = false },
            containerColor = BgCard,
            title = { Text("Новая зарубежная локация", color = GoldLight) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Название (напр. Germany #1)") })
                    OutlinedTextField(value = cc, onValueChange = { cc = it }, label = { Text("Код страны ISO (DE, NL, FI, US)") })
                    OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("IP:порт (напр. 185.10.20.30:51820)") })
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            api.createNode(serverUrl, token, name, cc, endpoint)
                                .onSuccess { cmd ->
                                    showAddNode = false
                                    deployCmdResult = cmd
                                    onRefresh()
                                }
                                .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_LONG).show() }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black)
                ) { Text("Создать") }
            },
            dismissButton = {
                TextButton(onClick = { showAddNode = false }) { Text("Отмена") }
            }
        )
    }

    deployCmdResult?.let { cmd ->
        AlertDialog(
            onDismissRequest = { deployCmdResult = null },
            containerColor = BgCard,
            title = { Text("Команда запуска агента на VPS", color = EmeraldOk) },
            text = {
                Text(cmd, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextWhite)
            },
            confirmButton = {
                Button(
                    onClick = {
                        copyText(context, "Deploy Cmd", cmd)
                        deployCmdResult = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black)
                ) { Text("Скопировать команду") }
            }
        )
    }
}

private fun starsAmountLabel(amount: Int): String {
    val absolute = kotlin.math.abs(amount)
    val lastTwo = absolute % 100
    val unit = when {
        lastTwo in 11..14 -> "звёзд"
        absolute % 10 == 1 -> "звезда"
        absolute % 10 in 2..4 -> "звезды"
        else -> "звёзд"
    }
    return "$amount $unit"
}

@Composable
private fun MarketingBillingTab(
    orders: List<AdminOrderItem>,
    promos: List<AdminPromoItem>,
    broadcasts: List<AdminBroadcastItem>,
    revenueRub: Double,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var subTab by remember { mutableIntStateOf(2) } // 0=Promos, 1=Broadcast, 2=Payments, 3=Pricing
    var promoCode by remember { mutableStateOf("") }
    var bonusDays by remember { mutableStateOf("7") }
    var maxUses by remember { mutableStateOf("100") }
    var broadcastMsg by remember { mutableStateOf("") }
    var monthlyRub by remember { mutableStateOf("") }
    var monthlyStars by remember { mutableStateOf("") }
    var monthlyUsdt by remember { mutableStateOf("") }
    var threeMonthDiscount by remember { mutableStateOf("") }
    var annualDiscount by remember { mutableStateOf("") }
    var pricingLoading by remember { mutableStateOf(false) }
    var pricingSaving by remember { mutableStateOf(false) }
    var pricingError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(serverUrl, token) {
        pricingLoading = true
        pricingError = null
        api.fetchBillingPricing(serverUrl, token)
            .onSuccess { snapshot ->
                monthlyRub = snapshot.pricing.monthlyPriceRub.toString()
                monthlyStars = snapshot.pricing.monthlyPriceStars.toString()
                monthlyUsdt = String.format(Locale.US, "%.2f", snapshot.pricing.monthlyPriceUsdt)
                threeMonthDiscount = snapshot.pricing.threeMonthDiscountPercent.toString()
                annualDiscount = snapshot.pricing.annualDiscountPercent.toString()
            }
            .onFailure { pricingError = it.message ?: "Не удалось загрузить тарифы" }
        pricingLoading = false
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        ) {
            listOf("🎁 Промокоды", "📢 Рассылка", "💳 Заказы (${orders.size})", "⚙ Тарифы").forEachIndexed { idx, title ->
                FilterChip(
                    selected = subTab == idx,
                    onClick = { subTab = idx },
                    label = { Text(title, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = GoldPrimary,
                        selectedLabelColor = Color.Black
                    )
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        when (subTab) {
            0 -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(BgCard)
                        .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Выпустить промокод (активация в боте: /promo КОД)", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = promoCode,
                            onValueChange = { promoCode = it.uppercase() },
                            label = { Text("Код (START7)") },
                            singleLine = true,
                            modifier = Modifier.weight(1.2f)
                        )
                        OutlinedTextField(
                            value = bonusDays,
                            onValueChange = { bonusDays = it },
                            label = { Text("+Дней") },
                            singleLine = true,
                            modifier = Modifier.weight(0.8f)
                        )
                        OutlinedTextField(
                            value = maxUses,
                            onValueChange = { maxUses = it },
                            label = { Text("Лимит") },
                            singleLine = true,
                            modifier = Modifier.weight(0.8f)
                        )
                    }
                    Button(
                        onClick = {
                            scope.launch {
                                api.createPromo(
                                    serverUrl,
                                    token,
                                    promoCode,
                                    bonusDays.toIntOrNull() ?: 7,
                                    0,
                                    maxUses.toIntOrNull() ?: 100
                                ).onSuccess {
                                    promoCode = ""
                                    onRefresh()
                                    Toast.makeText(context, "Промокод ${it.code} создан!", Toast.LENGTH_SHORT).show()
                                }.onFailure {
                                    Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Создать промокод", fontWeight = FontWeight.Bold) }
                }

                Spacer(Modifier.height(10.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(promos, key = { it.id }) { pr ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(BgCard)
                                .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(pr.code, color = GoldLight, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                                val maxStr = if (pr.maxUses > 0) "${pr.maxUses}" else "∞"
                                Text("+${pr.bonusDays} бонусных дней • Активаций: ${pr.usedCount} / $maxStr", color = TextMuted, fontSize = 12.sp)
                            }
                            Row {
                                TextButton(onClick = { copyText(context, "Promo", "/promo ${pr.code}") }) {
                                    Text("Копир.", color = CyanNeon, fontSize = 12.sp)
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        api.deletePromo(serverUrl, token, pr.id)
                                        onRefresh()
                                    }
                                }) {
                                    Text("Удалить", color = CoralRed, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(BgCard)
                        .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Массовая рассылка всем пользователям Telegram-бота", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    OutlinedTextField(
                        value = broadcastMsg,
                        onValueChange = { broadcastMsg = it },
                        label = { Text("Текст объявления (акции, новые локации, новости)") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            scope.launch {
                                api.sendBroadcast(serverUrl, token, broadcastMsg)
                                    .onSuccess { bc ->
                                        broadcastMsg = ""
                                        onRefresh()
                                        Toast.makeText(
                                            context,
                                            "Рассылка поставлена в очередь (${bc.targetPeerCount} получателей)",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    .onFailure { Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show() }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("📢 Отправить всем в Telegram", fontWeight = FontWeight.Bold) }
                }

                Spacer(Modifier.height(10.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(broadcasts, key = { it.id }) { b ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(BgCard)
                                .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
                                .padding(12.dp)
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    if (b.status == "sent") "✅ Доставлено (${b.sentCount})" else "⏳ В очереди (${b.targetPeerCount} чел.)",
                                    color = if (b.status == "sent") EmeraldOk else GoldPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(b.id, color = TextMuted, fontSize = 11.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(b.message, color = TextWhite, fontSize = 13.sp)
                        }
                    }
                }
            }

            2 -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(BgCard)
                        .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
                        .padding(14.dp)
                ) {
                    Text("Оплаченная выручка", color = TextMuted, fontSize = 12.sp)
                    Text("${revenueRub.toInt()} ₽", color = GoldLight, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(orders, key = { it.id }) { o ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(BgCard)
                                .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(o.planName, fontWeight = FontWeight.Bold, color = TextWhite)
                                val who = if (o.telegramUsername.isNotBlank()) "@${o.telegramUsername}" else "TG#${o.telegramUserId}"
                                Text("${o.provider} • $who", fontSize = 12.sp, color = TextMuted)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("${o.amount} ${o.currency}", fontWeight = FontWeight.Bold, color = GoldLight)
                                Text(
                                    o.status.uppercase(),
                                    fontSize = 11.sp,
                                    color = if (o.status == "paid") EmeraldOk else TextMuted
                                )
                            }
                        }
                    }
                }
            }

            3 -> {
                val baseRub = monthlyRub.toIntOrNull()
                val baseStars = monthlyStars.toIntOrNull()
                val baseUsdt = monthlyUsdt.replace(',', '.').toDoubleOrNull()
                val discount3 = threeMonthDiscount.toIntOrNull()
                val discount12 = annualDiscount.toIntOrNull()

                fun calcWhole(base: Int?, months: Int, discount: Int?): Int? {
                    if (base == null || discount == null || discount !in 0..90) return null
                    return (base.toDouble() * months * (100 - discount) / 100.0).roundToInt()
                }
                fun calcUsdt(base: Double?, months: Int, discount: Int?): Double? {
                    if (base == null || discount == null || discount !in 0..90) return null
                    return (base * months * (100 - discount) / 100.0 * 100.0).roundToInt() / 100.0
                }
                fun money(value: Double?): String = value?.let { String.format(Locale.US, "%.2f", it) } ?: "—"

                val threeRub = calcWhole(baseRub, 3, discount3)
                val yearRub = calcWhole(baseRub, 12, discount12)
                val threeStars = calcWhole(baseStars, 3, discount3)
                val yearStars = calcWhole(baseStars, 12, discount12)
                val threeUsdt = calcUsdt(baseUsdt, 3, discount3)
                val yearUsdt = calcUsdt(baseUsdt, 12, discount12)

                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(BgCard)
                            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Цены тарифов", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(
                            "Укажите цену за 1 месяц для каждого способа оплаты. Цены за 3 месяца и год рассчитаются автоматически по скидкам ниже.",
                            color = TextMuted,
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = monthlyRub,
                            onValueChange = { monthlyRub = it.filter(Char::isDigit).take(7) },
                            label = { Text("1 месяц — рубли (карта / СБП)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = monthlyStars,
                            onValueChange = { monthlyStars = it.filter(Char::isDigit).take(7) },
                            label = { Text("1 месяц — звёзды Telegram") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = monthlyUsdt,
                            onValueChange = { value ->
                                monthlyUsdt = value.filter { it.isDigit() || it == '.' || it == ',' }.take(12)
                            },
                            label = { Text("1 месяц — USDT") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(BgCard)
                            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Скидки от месячной базы", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        OutlinedTextField(
                            value = threeMonthDiscount,
                            onValueChange = { threeMonthDiscount = it.filter(Char::isDigit).take(2) },
                            label = { Text("Скидка за 3 месяца (%)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = annualDiscount,
                            onValueChange = { annualDiscount = it.filter(Char::isDigit).take(2) },
                            label = { Text("Скидка за 1 год (%)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("Скидка должна быть от 0 до 90%. Цена месяца всегда без скидки.", color = TextMuted, fontSize = 11.sp)
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(BgCard)
                            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Автоматический расчёт", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(
                            "1 месяц: ${baseRub?.let { "$it ₽" } ?: "—"} · ${baseStars?.let { starsAmountLabel(it) } ?: "—"} · ${money(baseUsdt)} USDT",
                            color = TextWhite,
                            fontSize = 12.sp
                        )
                        Text(
                            "3 месяца: ${threeRub?.let { "$it ₽" } ?: "—"} · ${threeStars?.let { starsAmountLabel(it) } ?: "—"} · ${money(threeUsdt)} USDT",
                            color = TextWhite,
                            fontSize = 12.sp
                        )
                        Text(
                            "1 год: ${yearRub?.let { "$it ₽" } ?: "—"} · ${yearStars?.let { starsAmountLabel(it) } ?: "—"} · ${money(yearUsdt)} USDT",
                            color = TextWhite,
                            fontSize = 12.sp
                        )
                        Text(
                            "Изменения повлияют на новые счета. Уже созданные счета сохранят прежнюю сумму.",
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }

                    pricingError?.let {
                        Text("Не удалось загрузить цены: $it", color = CoralRed, fontSize = 12.sp)
                    }
                    Button(
                        onClick = {
                            val rub = monthlyRub.toIntOrNull()
                            val stars = monthlyStars.toIntOrNull()
                            val usdt = monthlyUsdt.replace(',', '.').toDoubleOrNull()
                            val discount3Value = threeMonthDiscount.toIntOrNull()
                            val discount12Value = annualDiscount.toIntOrNull()
                            val invalid = rub == null || stars == null || usdt == null ||
                                discount3Value == null || discount3Value !in 0..90 ||
                                discount12Value == null || discount12Value !in 0..90
                            if (invalid) {
                                Toast.makeText(context, "Проверьте цены и скидки (0–90%)", Toast.LENGTH_LONG).show()
                            } else {
                                pricingSaving = true
                                scope.launch {
                                    api.updateBillingPricing(
                                        serverUrl,
                                        token,
                                        BillingPricing(
                                            monthlyPriceRub = rub!!,
                                            monthlyPriceStars = stars!!,
                                            monthlyPriceUsdt = usdt!!,
                                            threeMonthDiscountPercent = discount3Value!!,
                                            annualDiscountPercent = discount12Value!!
                                        )
                                    ).onSuccess { saved ->
                                        monthlyRub = saved.pricing.monthlyPriceRub.toString()
                                        monthlyStars = saved.pricing.monthlyPriceStars.toString()
                                        monthlyUsdt = String.format(Locale.US, "%.2f", saved.pricing.monthlyPriceUsdt)
                                        threeMonthDiscount = saved.pricing.threeMonthDiscountPercent.toString()
                                        annualDiscount = saved.pricing.annualDiscountPercent.toString()
                                        pricingError = null
                                        Toast.makeText(context, "Сохранено. Бот подхватит цены примерно за 20 секунд.", Toast.LENGTH_LONG).show()
                                    }.onFailure { error ->
                                        Toast.makeText(context, "Не удалось сохранить тарифы: ${error.message}", Toast.LENGTH_LONG).show()
                                    }
                                    pricingSaving = false
                                }
                            }
                        },
                        enabled = !pricingLoading && !pricingSaving,
                        colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (pricingLoading) "Загружаем цены…" else if (pricingSaving) "Сохраняем…" else "Сохранить тарифы", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SecurityBackupTab(
    activity: AdminMainActivity,
    prefs: AdminPreferences,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onCheckUpdate: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var bioEnabled by remember { mutableStateOf(prefs.biometricLockEnabled) }
    var alertsEnabled by remember { mutableStateOf(prefs.pushAlertsEnabled) }
    var exportingBackup by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Безопасность и резервное копирование", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = TextWhite)

        // Biometric Lock Switch
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(BgCard)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("🔒 Вход по отпечатку пальца / Face", color = GoldLight, fontWeight = FontWeight.Bold)
                    Text("Запрашивать биометрию при каждом открытии админ-пульта", color = TextMuted, fontSize = 12.sp)
                }
                Switch(
                    checked = bioEnabled,
                    onCheckedChange = { checked ->
                        if (checked && !activity.canUseBiometrics()) {
                            Toast.makeText(context, "На устройстве не настроен отпечаток/блокировка экрана", Toast.LENGTH_LONG).show()
                        } else {
                            bioEnabled = checked
                            prefs.biometricLockEnabled = checked
                        }
                    }
                )
            }

            HorizontalDivider(color = CardBorder)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("🔔 Push-уведомления администратора", color = GoldLight, fontWeight = FontWeight.Bold)
                    Text("Мгновенные оповещения о новых оплатах в кассе и падении нод", color = TextMuted, fontSize = 12.sp)
                }
                Switch(
                    checked = alertsEnabled,
                    onCheckedChange = {
                        alertsEnabled = it
                        prefs.pushAlertsEnabled = it
                    }
                )
            }
        }

        // 1-Tap Full Database Backup Export & Share to Telegram Saved Messages
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(BgCard)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("💾 Бэкап базы данных в 1 касание", color = GoldLight, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                "Скачивает полный слепок базы (все клиенты, крипто-ключи, привязанные устройства, ноды, заказы и промокоды) и позволяет сохранить файл или отправить себе в «Избранное» Telegram.",
                color = TextMuted,
                fontSize = 12.sp
            )
            Button(
                onClick = {
                    exportingBackup = true
                    scope.launch {
                        api.exportBackupJson(serverUrl, token)
                            .onSuccess { rawJson ->
                                val dir = File(context.cacheDir, "backups").apply { mkdirs() }
                                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                                val backupFile = File(dir, "astravpn-backup-$stamp.json")
                                backupFile.writeText(rawJson, Charsets.UTF_8)

                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    backupFile
                                )
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/json"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, "AstraVPN Backup $stamp")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Сохранить бэкап базы AstraVPN"))
                            }
                            .onFailure { e ->
                                Toast.makeText(context, "Ошибка бэкапа: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        exportingBackup = false
                    }
                },
                enabled = !exportingBackup,
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text(
                    if (exportingBackup) "Формируем слепок базы..." else "📥 Скачать и отправить бэкап (.JSON)",
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Commercial customer links: "Продлить" bot, support chat, privacy/offer page
        ClientLinksCard(serverUrl = serverUrl, token = token, api = api)

        // App Self-Update & Web Panel Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(BgCard)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Обновление пульта AstraVPN Admin", color = GoldLight, fontWeight = FontWeight.Bold)
            Text("Текущая версия: v${AdminApkUpdater.ADMIN_VERSION_NAME} (build ${AdminApkUpdater.ADMIN_VERSION_CODE})", color = TextMuted, fontSize = 12.sp)
            OutlinedButton(onClick = onCheckUpdate, modifier = Modifier.fillMaxWidth()) {
                Text("Проверить обновления Admin APK", color = GoldPrimary)
            }
        }
    }
}

@Composable
private fun ClientLinksCard(serverUrl: String, token: String, api: AdminApiClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var renewUrl by remember { mutableStateOf("") }
    var supportUrl by remember { mutableStateOf("") }
    var privacyUrl by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(serverUrl, token) {
        api.fetchClientLinks(serverUrl, token).onSuccess { links ->
            renewUrl = links.botRenewUrl
            supportUrl = links.supportUrl
            privacyUrl = links.privacyUrl
        }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(BgCard)
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "Ссылки для клиентов",
            color = GoldLight,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
        Text(
            "Кнопки «Продлить» и «Поддержка» в приложении ведут на эти адреса",
            color = TextMuted,
            fontSize = 11.sp
        )
        OutlinedTextField(
            value = renewUrl,
            onValueChange = { renewUrl = it },
            label = { Text("Telegram-бот продления (https://t.me/...)", fontSize = 11.sp) },
            singleLine = true,
            enabled = !loading,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = supportUrl,
            onValueChange = { supportUrl = it },
            label = { Text("Поддержка (https://t.me/...)", fontSize = 11.sp) },
            singleLine = true,
            enabled = !loading,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = privacyUrl,
            onValueChange = { privacyUrl = it },
            label = { Text("Политика и оферта (https://...)", fontSize = 11.sp) },
            singleLine = true,
            enabled = !loading,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = {
                saving = true
                scope.launch {
                    api.updateClientLinks(serverUrl, token, renewUrl, supportUrl, privacyUrl)
                        .onSuccess {
                            Toast.makeText(context, "Ссылки сохранены на сервере", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { e ->
                            Toast.makeText(context, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    saving = false
                }
            },
            enabled = !loading && !saving,
            colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (saving) "Сохраняем…" else "Сохранить ссылки",
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun CreatePeerDialog(
    onDismiss: () -> Unit,
    onCreate: (String, Int, Double, Int, String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var days by remember { mutableStateOf("30") }
    var quota by remember { mutableStateOf("0") }
    var maxDevs by remember { mutableStateOf("3") }
    var note by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgCard,
        title = { Text("Выпустить новый ключ", color = GoldLight, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Имя клиента (напр. @ivan)") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = days, onValueChange = { days = it }, label = { Text("Дней (0=∞)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = maxDevs, onValueChange = { maxDevs = it }, label = { Text("Устройств") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(value = quota, onValueChange = { quota = it }, label = { Text("Лимит трафика ГБ (0 = безлимит)") }, singleLine = true)
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("Заметка") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.isNotBlank()) {
                        onCreate(
                            name.trim(),
                            days.toIntOrNull() ?: 30,
                            quota.toDoubleOrNull() ?: 0.0,
                            (maxDevs.toIntOrNull() ?: 3).coerceIn(1, 50),
                            note.trim()
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black)
            ) { Text("Создать ключ", fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

@Composable
private fun PeerExportQrDialog(
    peer: AdminPeerItem,
    export: AdminPeerConfigExport,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val shareLink = export.subscriptionUrl.ifBlank { export.astraUri }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgCard,
        title = { Text("Ключ: ${peer.name}", color = GoldLight, fontWeight = FontWeight.Bold) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                export.qrBitmap?.let { bmp ->
                    Box(
                        modifier = Modifier
                            .size(210.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(bitmap = bmp.asImageBitmap(), contentDescription = "QR", modifier = Modifier.fillMaxSize())
                    }
                    Spacer(Modifier.height(12.dp))
                }
                Text(
                    "Код подписки: ${export.subscriptionToken}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = EmeraldOk,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                Intent.EXTRA_TEXT,
                                "🛡 Ваш ключ подключения AstraVPN:\n\n$shareLink\n\nКод подписки: ${export.subscriptionToken}"
                            )
                        }
                        context.startActivity(Intent.createChooser(sendIntent, "Отправить ключ клиенту"))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GoldPrimary, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Отправить клиенту (Telegram / WhatsApp)", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { copyText(context, "AstraVPN Key", shareLink) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Скопировать ссылку-ключ", color = TextWhite)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть", color = GoldPrimary) }
        }
    )
}

private fun copyText(context: Context, label: String, text: String) {
    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cb.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "Скопировано в буфер обмена", Toast.LENGTH_SHORT).show()
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes Б"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f КБ", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f МБ", mb)
    return String.format(Locale.US, "%.2f ГБ", mb / 1024.0)
}

private fun formatUptime(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    return "${h}ч ${m}м"
}

private fun formatExpiryShort(iso: String): String {
    if (iso.isBlank() || iso == "null") return "Бессрочно"
    return iso.take(10)
}
