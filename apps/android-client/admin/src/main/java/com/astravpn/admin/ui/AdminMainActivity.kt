package com.astravpn.admin.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.admin.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Cyber-Gold / Violet Admin Command Palette
private val AdminBgTop = Color(0xFF06070F)
private val AdminBgBot = Color(0xFF0E1022)
private val AdminGold = Color(0xFFFBBF24)
private val AdminAmber = Color(0xFFF59E0B)
private val AdminViolet = Color(0xFFA78BFA)
private val AdminEmerald = Color(0xFF34D399)
private val AdminMuted = Color(0xFF94A3B8)
private val AdminGlassBorder = Color(0x33FBBF24)

class AdminMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val scheme = darkColorScheme(
                primary = AdminGold,
                secondary = AdminViolet,
                background = AdminBgTop,
                surface = Color(0xFF11152B)
            )
            MaterialTheme(colorScheme = scheme) {
                AstraAdminApp()
            }
        }
    }
}

private enum class AdminTab(val label: String, val icon: String) {
    OVERVIEW("Дашборд", "📊"),
    PEERS("Клиенты", "🔑"),
    NODES("Ноды", "🌍"),
    BILLING("Касса", "💳")
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.lastIndex) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "$bytes B" else String.format("%.1f %s", v, units[i])
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("AstraVPN", text))
}

private fun shareText(context: Context, text: String) {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        putExtra(Intent.EXTRA_TEXT, text)
        type = "text/plain"
    }
    context.startActivity(Intent.createChooser(sendIntent, "Отправить ключ клиенту"))
}

@Composable
private fun AdminCard(
    modifier: Modifier = Modifier,
    border: Color = AdminGlassBorder,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Brush.verticalGradient(listOf(Color(0xD9131830), Color(0xCC0B0E1F))))
            .border(1.dp, border, RoundedCornerShape(18.dp))
            .padding(14.dp),
        content = content
    )
}

@Composable
fun AstraAdminApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { AdminPreferences(context) }
    val api = remember { AdminApiClient() }

    var showSplash by remember { mutableStateOf(true) }
    var serverUrl by remember { mutableStateOf(prefs.serverUrl) }
    var password by remember { mutableStateOf("") }
    var bearerToken by remember { mutableStateOf(prefs.bearerToken) }
    var isLoggedIn by remember { mutableStateOf(prefs.serverUrl.isNotBlank() && prefs.bearerToken.isNotBlank()) }

    var currentTab by remember { mutableStateOf(AdminTab.OVERVIEW) }
    var overview by remember { mutableStateOf<AdminOverview?>(null) }
    var peers by remember { mutableStateOf<List<AdminPeerItem>>(emptyList()) }
    var nodes by remember { mutableStateOf<List<AdminNodeItem>>(emptyList()) }
    var orders by remember { mutableStateOf<List<AdminOrderItem>>(emptyList()) }

    var notice by remember { mutableStateOf<String?>(null) }
    var showCreatePeerDialog by remember { mutableStateOf(false) }
    var showCreateNodeDialog by remember { mutableStateOf(false) }
    var exportedConfig by remember { mutableStateOf<Pair<String, AdminPeerConfigExport>?>(null) }
    var deployCmdResult by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        delay(1450)
        showSplash = false
    }

    suspend fun refreshAll() {
        if (!isLoggedIn || serverUrl.isBlank()) return
        api.fetchOverview(serverUrl, bearerToken).onSuccess { overview = it }
            .onFailure { err ->
                if (err.message?.contains("401") == true || err.message?.contains("authentication") == true) {
                    isLoggedIn = false
                    prefs.bearerToken = ""
                }
            }
        api.fetchPeers(serverUrl, bearerToken).onSuccess { peers = it }
        api.fetchNodes(serverUrl, bearerToken).onSuccess { nodes = it }
        api.fetchOrders(serverUrl, bearerToken).onSuccess { orders = it }
    }

    // Live 3-second polling while Admin app is open and logged in
    LaunchedEffect(isLoggedIn, serverUrl, bearerToken) {
        if (!isLoggedIn) return@LaunchedEffect
        refreshAll()
        while (isActive) {
            delay(3000)
            refreshAll()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (!isLoggedIn) {
            AdminLoginScreen(
                serverUrl = serverUrl,
                password = password,
                errorNotice = notice,
                onUrlChange = { serverUrl = it },
                onPassChange = { password = it },
                onSubmit = {
                    notice = null
                    scope.launch {
                        api.login(serverUrl, password)
                            .onSuccess { tok ->
                                bearerToken = tok
                                prefs.serverUrl = serverUrl
                                prefs.bearerToken = tok
                                isLoggedIn = true
                            }
                            .onFailure { err -> notice = "Ошибка входа: ${err.message}" }
                    }
                }
            )
        } else {
            Scaffold(
                containerColor = AdminBgTop,
                bottomBar = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xF2080A16))
                            .border(1.dp, Color(0x22FBBF24))
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        AdminTab.entries.forEach { tab ->
                            val sel = currentTab == tab
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (sel) Color(0x28F59E0B) else Color.Transparent)
                                    .clickable { currentTab = tab }
                                    .padding(vertical = 6.dp)
                            ) {
                                Text(tab.icon, fontSize = 15.sp)
                                Text(
                                    tab.label,
                                    color = if (sel) AdminGold else AdminMuted,
                                    fontSize = 11.sp,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            ) { pad ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(listOf(AdminBgTop, AdminBgBot)))
                        .padding(pad)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    // Top Admin Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Brush.linearGradient(listOf(AdminAmber, AdminViolet))),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("👑", fontSize = 17.sp)
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text("AstraVPN Admin", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                                Text(
                                    overview?.publicEndpoint ?: serverUrl,
                                    color = AdminGold,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                onClick = { showCreatePeerDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = AdminGold),
                                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 6.dp)
                            ) {
                                Text("+ Ключ", color = Color(0xFF140E02), fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                            }
                            TextButton(onClick = {
                                isLoggedIn = false
                                prefs.bearerToken = ""
                            }) {
                                Text("Выйти", color = AdminMuted, fontSize = 11.sp)
                            }
                        }
                    }

                    notice?.let { msg ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x28F59E0B))
                                .clickable { notice = null }
                                .padding(10.dp)
                        ) {
                            Text(msg, color = AdminGold, fontSize = 12.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    when (currentTab) {
                        AdminTab.OVERVIEW -> AdminOverviewTab(
                            overview = overview,
                            onRunSelfTest = { proto ->
                                notice = "Запуск E2E самотеста ($proto)..."
                                scope.launch {
                                    api.runSelfTest(serverUrl, bearerToken, proto)
                                        .onSuccess { res -> notice = res; refreshAll() }
                                        .onFailure { err -> notice = "Ошибка: ${err.message}" }
                                }
                            }
                        )

                        AdminTab.PEERS -> AdminPeersTab(
                            peers = peers,
                            onOpenCreate = { showCreatePeerDialog = true },
                            onExportQr = { peer ->
                                scope.launch {
                                    api.exportPeerConfig(serverUrl, bearerToken, peer.id)
                                        .onSuccess { exp -> exportedConfig = peer.name to exp }
                                        .onFailure { err -> notice = err.message }
                                }
                            },
                            onToggle = { peer ->
                                scope.launch {
                                    api.togglePeer(serverUrl, bearerToken, peer.id, !peer.enabled)
                                    refreshAll()
                                }
                            },
                            onResetDevices = { peer ->
                                scope.launch {
                                    api.resetPeerDevices(serverUrl, bearerToken, peer.id)
                                    notice = "Смартфоны отвязаны для ${peer.name}"
                                    refreshAll()
                                }
                            },
                            onDelete = { peer ->
                                scope.launch {
                                    api.deletePeer(serverUrl, bearerToken, peer.id)
                                    refreshAll()
                                }
                            }
                        )

                        AdminTab.NODES -> AdminNodesTab(
                            nodes = nodes,
                            deployCmd = deployCmdResult,
                            onAddNode = { showCreateNodeDialog = true },
                            onCopyCmd = { cmd ->
                                copyToClipboard(context, cmd)
                                notice = "Команда развёртывания ноды скопирована"
                            },
                            onDeleteNode = { node ->
                                scope.launch {
                                    api.deleteNode(serverUrl, bearerToken, node.id)
                                    refreshAll()
                                }
                            }
                        )

                        AdminTab.BILLING -> AdminBillingTab(
                            orders = orders,
                            revenueRub = overview?.totalRevenueRub ?: 0.0
                        )
                    }
                }
            }
        }

        // Create Subscription Modal
        if (showCreatePeerDialog) {
            CreatePeerDialog(
                onDismiss = { showCreatePeerDialog = false },
                onCreate = { name, days, quota, note ->
                    showCreatePeerDialog = false
                    scope.launch {
                        api.createPeer(serverUrl, bearerToken, name, days, quota, note)
                            .onSuccess { created ->
                                refreshAll()
                                api.exportPeerConfig(serverUrl, bearerToken, created.id)
                                    .onSuccess { exp -> exportedConfig = created.name to exp }
                            }
                            .onFailure { err -> notice = "Ошибка: ${err.message}" }
                    }
                }
            )
        }

        // Add Secondary VPS Node Modal
        if (showCreateNodeDialog) {
            CreateNodeDialog(
                onDismiss = { showCreateNodeDialog = false },
                onCreate = { name, cc, region, endpoint ->
                    showCreateNodeDialog = false
                    scope.launch {
                        api.createNode(serverUrl, bearerToken, name, cc, region, endpoint)
                            .onSuccess { cmd ->
                                deployCmdResult = cmd
                                currentTab = AdminTab.NODES
                                refreshAll()
                            }
                            .onFailure { err -> notice = "Ошибка: ${err.message}" }
                    }
                }
            )
        }

        // Export QR & Share Key Modal
        exportedConfig?.let { (peerName, exp) ->
            AlertDialog(
                onDismissRequest = { exportedConfig = null },
                containerColor = Color(0xFF0E1226),
                title = {
                    Text("Ключ клиента: $peerName", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        exp.qrBitmap?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "QR",
                                modifier = Modifier
                                    .size(180.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White)
                                    .padding(8.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                        Text("Код подписки для Android:", color = AdminMuted, fontSize = 11.sp)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            exp.subscriptionToken,
                            color = AdminGold,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    copyToClipboard(context, exp.subscriptionToken)
                                    notice = "Код sub_... скопирован"
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Копировать", color = AdminGold, fontSize = 12.sp)
                            }
                            Button(
                                onClick = {
                                    val msg = "🛡 Ваш доступ к AstraVPN!\n\n" +
                                        "1. Скачайте приложение: https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/AstraVPN-Android.apk\n" +
                                        "2. Сервер: ${api.normalizeBaseUrl(serverUrl)}\n" +
                                        "3. Код подписки: ${exp.subscriptionToken}"
                                    shareText(context, msg)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AdminGold),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Поделиться", color = Color(0xFF140E02), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { exportedConfig = null }) {
                        Text("Закрыть", color = Color.White)
                    }
                }
            )
        }

        // Animated Golden Admin Boot Splash
        AdminBootSplash(visible = showSplash)
    }
}

@Composable
private fun AdminBootSplash(visible: Boolean) {
    AnimatedVisibility(visible = visible, exit = fadeOut(tween(450))) {
        val inf = rememberInfiniteTransition(label = "adm")
        val spin by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(3400, easing = LinearEasing)),
            label = "spin"
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(AdminBgTop, Color(0xFF130E24), AdminBgTop))),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.size(150.dp)) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val c = Offset(size.width / 2f, size.height / 2f)
                        rotate(spin, pivot = c) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    0.0f to Color.Transparent,
                                    0.6f to AdminViolet.copy(alpha = 0.4f),
                                    0.92f to AdminGold,
                                    1.0f to Color.Transparent,
                                    center = c
                                ),
                                radius = size.minDimension * 0.45f,
                                center = c,
                                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                    }
                    Text("👑", fontSize = 52.sp)
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text("ASTRA ADMIN", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 3.sp)
                Text("CONTROL PLANE COMMANDER", color = AdminGold, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            }
        }
    }
}

@Composable
private fun AdminLoginScreen(
    serverUrl: String,
    password: String,
    errorNotice: String?,
    onUrlChange: (String) -> Unit,
    onPassChange: (String) -> Unit,
    onSubmit: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(AdminBgTop, AdminBgBot)))
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("👑", fontSize = 46.sp)
        Spacer(modifier = Modifier.height(8.dp))
        Text("AstraVPN Admin", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
        Text("Мобильный пульт управления вашим сервером", color = AdminMuted, fontSize = 12.sp)
        Spacer(modifier = Modifier.height(24.dp))

        AdminCard(modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = onUrlChange,
                label = { Text("Адрес сервера (http://IP:8080 или https://домен)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = password,
                onValueChange = onPassChange,
                label = { Text("Пароль администратора") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            errorNotice?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(it, color = Color(0xFFF87171), fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = onSubmit,
                colors = ButtonDefaults.buttonColors(containerColor = AdminGold),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Подключиться к Control Plane", color = Color(0xFF140E02), fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}

@Composable
private fun AdminOverviewTab(
    overview: AdminOverview?,
    onRunSelfTest: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            AdminCard(modifier = Modifier.weight(1f)) {
                Text("ОНЛАЙН ТУННЕЛИ", color = AdminMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("${overview?.activeSessions ?: 0}", color = AdminEmerald, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
                Text("из ${overview?.totalPeers ?: 0} подписок", color = AdminMuted, fontSize = 11.sp)
            }
            AdminCard(modifier = Modifier.weight(1f)) {
                Text("ВЫРУЧКА КАССЫ", color = AdminMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("${overview?.totalRevenueRub?.toInt() ?: 0} ₽", color = AdminGold, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
                Text("Заказов: ${overview?.totalOrders ?: 0}", color = AdminMuted, fontSize = 11.sp)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            AdminCard(modifier = Modifier.weight(1f)) {
                Text("ТРАФИК ВСЕГО", color = AdminMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                val total = (overview?.allTimeRxBytes ?: 0L) + (overview?.allTimeTxBytes ?: 0L)
                Text(formatBytes(total), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text("БД: ${overview?.storageEngine ?: "SQLite"}", color = AdminMuted, fontSize = 11.sp)
            }
            AdminCard(modifier = Modifier.weight(1f)) {
                Text("УЗЛЫ КЛАСТЕРА", color = AdminMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text("${overview?.totalNodes ?: 1} VPS", color = AdminViolet, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text("Dual-Transport OK", color = AdminEmerald, fontSize = 11.sp)
            }
        }

        AdminCard(modifier = Modifier.fillMaxWidth()) {
            Text("Живая проверка сервера (E2E Self-Test)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Text("Проверяет шифрование X25519 + AES-256-GCM на вашем сервере:", color = AdminMuted, fontSize = 11.sp)
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { onRunSelfTest("udp") },
                    colors = ButtonDefaults.buttonColors(containerColor = AdminGold),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Тест UDP", color = Color(0xFF140E02), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { onRunSelfTest("tls") },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Тест TLS 1.3", color = AdminGold, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun AdminPeersTab(
    peers: List<AdminPeerItem>,
    onOpenCreate: () -> Unit,
    onExportQr: (AdminPeerItem) -> Unit,
    onToggle: (AdminPeerItem) -> Unit,
    onResetDevices: (AdminPeerItem) -> Unit,
    onDelete: (AdminPeerItem) -> Unit
) {
    if (peers.isEmpty()) {
        AdminCard(modifier = Modifier.fillMaxWidth()) {
            Text("Подписок пока нет", color = Color.White, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Button(onClick = onOpenCreate, colors = ButtonDefaults.buttonColors(containerColor = AdminGold)) {
                Text("+ Выпустить первый ключ", color = Color(0xFF140E02), fontWeight = FontWeight.Bold)
            }
        }
        return
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.fillMaxSize()) {
        items(peers, key = { it.id }) { p ->
            AdminCard(
                modifier = Modifier.fillMaxWidth(),
                border = if (p.online) AdminEmerald else AdminGlassBorder
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(p.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(
                            "VIP ${p.assignedIp} · Устройств: ${p.devicesUsed}/${p.maxDevices} · ${formatBytes(p.bytesRx + p.bytesTx)}",
                            color = AdminMuted,
                            fontSize = 11.sp
                        )
                    }
                    Text(
                        text = when {
                            !p.allowed -> "БЛОК"
                            p.online -> "● ОНЛАЙН"
                            else -> "ОФЛАЙН"
                        },
                        color = when {
                            !p.allowed -> Color(0xFFF87171)
                            p.online -> AdminEmerald
                            else -> AdminMuted
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { onExportQr(p) },
                        colors = ButtonDefaults.buttonColors(containerColor = AdminGold),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1.2f)
                    ) {
                        Text("QR / Ключ", color = Color(0xFF140E02), fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = { onResetDevices(p) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Сброс устр.", color = AdminViolet, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = { onToggle(p) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(0.8f)
                    ) {
                        Text(if (p.enabled) "Стоп" else "Вкл", color = Color.White, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = { onDelete(p) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(0.7f)
                    ) {
                        Text("✕", color = Color(0xFFF87171), fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun AdminNodesTab(
    nodes: List<AdminNodeItem>,
    deployCmd: String?,
    onAddNode: () -> Unit,
    onCopyCmd: (String) -> Unit,
    onDeleteNode: (AdminNodeItem) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Узлы кластера (${nodes.size})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Button(
                onClick = onAddNode,
                colors = ButtonDefaults.buttonColors(containerColor = AdminViolet)
            ) {
                Text("+ Добавить VPS", color = Color(0xFF0F0720), fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
        deployCmd?.let { cmd ->
            Spacer(modifier = Modifier.height(8.dp))
            AdminCard(modifier = Modifier.fillMaxWidth(), border = AdminViolet) {
                Text("Команда для запуска на втором VPS:", color = AdminViolet, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(cmd, color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { onCopyCmd(cmd) }, colors = ButtonDefaults.buttonColors(containerColor = AdminViolet)) {
                    Text("Скопировать команду", color = Color(0xFF0F0720), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            items(nodes, key = { it.id }) { n ->
                AdminCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${n.countryCode} · ${n.name}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("${n.endpoint} · Сессий: ${n.activeSessions} (${n.loadPercent}%)", color = AdminMuted, fontSize = 11.sp)
                        }
                        if (!n.isLocal) {
                            TextButton(onClick = { onDeleteNode(n) }) {
                                Text("Удалить", color = Color(0xFFF87171), fontSize = 11.sp)
                            }
                        } else {
                            Text("Primary", color = AdminEmerald, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdminBillingTab(orders: List<AdminOrderItem>, revenueRub: Double) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            "Подтверждённая выручка: ${revenueRub.toInt()} ₽",
            color = AdminGold,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 16.sp
        )
        Spacer(modifier = Modifier.height(10.dp))
        if (orders.isEmpty()) {
            AdminCard(modifier = Modifier.fillMaxWidth()) {
                Text("Платежей пока нет", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Заказы из Telegram-бота появятся здесь автоматически.", color = AdminMuted, fontSize = 12.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                items(orders, key = { it.id }) { o ->
                    AdminCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(o.planName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text("TG ${o.telegramUserId} · ${o.provider}", color = AdminMuted, fontSize = 11.sp)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("${o.amount} ${o.currency}", color = AdminGold, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(
                                    if (o.status == "paid") "✓ Оплачен" else "Ожидает",
                                    color = if (o.status == "paid") AdminEmerald else AdminMuted,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreatePeerDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, days: Int, quotaGb: Double, note: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var days by remember { mutableStateOf("30") }
    var quota by remember { mutableStateOf("0") }
    var note by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1226),
        title = { Text("Новая подписка клиента", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Имя клиента *") }, singleLine = true)
                OutlinedTextField(value = days, onValueChange = { days = it }, label = { Text("Срок дней (0 = бессрочно)") }, singleLine = true)
                OutlinedTextField(value = quota, onValueChange = { quota = it }, label = { Text("Лимит ГБ (0 = безлимит)") }, singleLine = true)
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("Заметка / @telegram") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                onClick = {
                    onCreate(
                        name.trim(),
                        days.toIntOrNull() ?: 30,
                        quota.toDoubleOrNull() ?: 0.0,
                        note.trim()
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = AdminGold)
            ) {
                Text("Создать", color = Color(0xFF140E02), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена", color = AdminMuted) }
        }
    )
}

@Composable
private fun CreateNodeDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, cc: String, region: String, endpoint: String) -> Unit
) {
    var name by remember { mutableStateOf("Germany #1") }
    var cc by remember { mutableStateOf("DE") }
    var region by remember { mutableStateOf("Frankfurt, DE") }
    var endpoint by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1226),
        title = { Text("Добавить зарубежный VPS", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Название локации *") }, singleLine = true)
                OutlinedTextField(value = cc, onValueChange = { cc = it }, label = { Text("Код страны ISO-2 (NL, DE, FI)") }, singleLine = true)
                OutlinedTextField(value = region, onValueChange = { region = it }, label = { Text("Город / Регион") }, singleLine = true)
                OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("IP:51820 второго VPS *") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && endpoint.isNotBlank(),
                onClick = { onCreate(name.trim(), cc.trim().uppercase(), region.trim(), endpoint.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = AdminViolet)
            ) {
                Text("Добавить", color = Color(0xFF0F0720), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена", color = AdminMuted) }
        }
    )
}
