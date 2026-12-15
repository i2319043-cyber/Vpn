package com.astravpn.admin.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.admin.data.AdminApiClient
import com.astravpn.admin.data.AdminNodeItem
import com.astravpn.admin.data.AdminOverview
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

private val DashboardBg = Color(0xFF080B13)
private val DashboardCard = Color(0xFF111622)
private val DashboardRaised = Color(0xFF1A2230)
private val DashboardGold = Color(0xFFF2B84B)
private val DashboardGoldLight = Color(0xFFFFDA86)
private val DashboardGreen = Color(0xFF4BD6A0)
private val DashboardCyan = Color(0xFF7BD8E8)
private val DashboardViolet = Color(0xFFAD9AFF)
private val DashboardRed = Color(0xFFFF7384)
private val DashboardText = Color(0xFFF4F3EF)
private val DashboardMuted = Color(0xFF969EAE)
private val DashboardBorder = Color(0x20FFFFFF)

@Composable
fun AdminDashboard(
    overview: AdminOverview?,
    nodes: List<AdminNodeItem>,
    rxHistory: List<Float>,
    txHistory: List<Float>,
    syncError: String,
    serverUrl: String,
    token: String,
    api: AdminApiClient,
    onNavigate: (Int) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 17.dp, end = 16.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column {
                    Text(
                        "СВОДКА СЕРВЕРА",
                        color = DashboardMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp
                    )
                    Text(
                        "Всё под контролем",
                        color = DashboardText,
                        fontSize = 23.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.6).sp
                    )
                }
                Text(
                    if (syncError.isBlank() && overview != null) "ОБНОВЛЕНО" else "СТАТУС",
                    color = if (syncError.isBlank() && overview != null) DashboardGreen else DashboardMuted,
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
            }
        }

        item { ServerHealthCard(overview = overview, syncError = syncError) }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                DashboardMetricCard(
                    modifier = Modifier.weight(1f),
                    label = "VPN-СЕССИИ",
                    value = overview?.activeSessions?.toString() ?: "—",
                    detail = "подключены сейчас",
                    accent = DashboardGreen,
                    symbol = "↗"
                )
                DashboardMetricCard(
                    modifier = Modifier.weight(1f),
                    label = "АКТИВНЫЕ КЛИЕНТЫ",
                    value = if (overview == null) "—" else "${overview.enabledPeers} / ${overview.totalPeers}",
                    detail = "разрешённых ключей",
                    accent = DashboardGoldLight,
                    symbol = "♙"
                )
            }
        }

        item {
            val revenue = overview?.let { formatRevenue(it.totalRevenueRub) } ?: "—"
            val nodeCount = overview?.totalNodes?.toString() ?: nodes.size.takeIf { it > 0 }?.toString() ?: "—"
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                DashboardMetricCard(
                    modifier = Modifier.weight(1f),
                    label = "ВЫРУЧКА",
                    value = revenue,
                    detail = overview?.let { "${it.totalOrders} заказов" } ?: "—",
                    accent = DashboardViolet,
                    symbol = "₽"
                )
                DashboardMetricCard(
                    modifier = Modifier.weight(1f),
                    label = "УЗЛЫ КЛАСТЕРА",
                    value = nodeCount,
                    detail = "зарегистрировано",
                    accent = DashboardCyan,
                    symbol = "⌘"
                )
            }
        }

        item { TrafficCard(overview = overview, rxHistory = rxHistory, txHistory = txHistory) }

        item { SystemDetailsCard(overview = overview) }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                DashboardSectionTitle(title = "Быстрый доступ")
                Row(horizontalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.fillMaxWidth()) {
                    DashboardAction(
                        modifier = Modifier.weight(1f),
                        title = "Клиенты",
                        subtitle = "CRM и ключи",
                        symbol = "♙",
                        onClick = { onNavigate(1) }
                    )
                    DashboardAction(
                        modifier = Modifier.weight(1f),
                        title = "Серверы",
                        subtitle = "Узлы кластера",
                        symbol = "◎",
                        onClick = { onNavigate(2) }
                    )
                }
            }
        }

        item { TunnelSelfTestCard(serverUrl = serverUrl, token = token, api = api) }
    }
}

@Composable
private fun ServerHealthCard(overview: AdminOverview?, syncError: String) {
    val isError = syncError.isNotBlank()
    val isReady = overview != null && !isError
    val statusColor = when {
        isError -> DashboardRed
        isReady -> DashboardGreen
        else -> DashboardGold
    }
    val statusLabel = when {
        isError -> "НЕТ СВЯЗИ С ПАНЕЛЬЮ"
        isReady -> "CONTROL PLANE ДОСТУПЕН"
        else -> "СИНХРОНИЗАЦИЯ"
    }
    val title = when {
        isError -> "Проверьте подключение"
        isReady -> "Сервер работает"
        else -> "Загружаем состояние"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        if (isError) Color(0xFF281A21) else Color(0xFF14231F),
                        DashboardCard,
                        Color(0xFF121722)
                    )
                )
            )
            .border(1.dp, statusColor.copy(alpha = 0.22f), RoundedCornerShape(20.dp))
            .padding(15.dp)
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
                    Text(
                        statusLabel,
                        color = statusColor,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(9.dp))
                Text(title, color = DashboardText, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                Spacer(Modifier.height(3.dp))
                Text(
                    when {
                        isError -> syncError
                        overview != null -> overview.serverName
                        else -> "Получаем актуальные данные Control Plane"
                    },
                    color = DashboardMuted,
                    fontSize = 10.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(statusColor.copy(alpha = 0.10f))
                    .border(1.dp, statusColor.copy(alpha = 0.16f), RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(if (isError) "!" else if (isReady) "✓" else "…", color = statusColor, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
        }

        Spacer(Modifier.height(13.dp))
        Row(
            modifier = Modifier.fillMaxWidth().border(
                width = 0.5.dp,
                color = Color.White.copy(alpha = 0.07f),
                shape = RoundedCornerShape(11.dp)
            ).padding(horizontal = 11.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            DashboardMeta(label = "АПТАЙМ", value = overview?.let { formatDashboardUptime(it.uptimeSeconds) } ?: "—")
            DashboardMeta(label = "VPN-СЕССИИ", value = overview?.activeSessions?.toString() ?: "—")
            DashboardMeta(
                label = "ХРАНИЛИЩЕ",
                value = overview?.storageEngine?.ifBlank { "—" } ?: "—",
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun DashboardMeta(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(label, color = DashboardMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.7.sp)
        Spacer(Modifier.height(3.dp))
        Text(value, color = DashboardText, fontSize = 9.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DashboardMetricCard(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    detail: String,
    accent: Color,
    symbol: String
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(17.dp))
            .background(Brush.linearGradient(listOf(DashboardCard, Color(0xFF0F141E))))
            .border(1.dp, DashboardBorder, RoundedCornerShape(17.dp))
            .padding(horizontal = 12.dp, vertical = 11.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(
                modifier = Modifier.size(23.dp).clip(RoundedCornerShape(7.dp)).background(accent.copy(alpha = 0.11f)),
                contentAlignment = Alignment.Center
            ) {
                Text(symbol, color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                label,
                color = DashboardMuted,
                fontSize = 7.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.35.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(9.dp))
        Text(value, color = DashboardText, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(3.dp))
        Text(detail, color = DashboardMuted, fontSize = 8.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TrafficCard(overview: AdminOverview?, rxHistory: List<Float>, txHistory: List<Float>) {
    val currentRx = rxHistory.lastOrNull() ?: 0f
    val currentTx = txHistory.lastOrNull() ?: 0f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(19.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(19.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Column {
                Text("НАГРУЗКА КАНАЛА", color = DashboardMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.9.sp)
                Spacer(Modifier.height(5.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("↓ ${if (overview != null) formatTrafficRate(currentRx) else "—"}", color = DashboardGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Text("↑ ${if (overview != null) formatTrafficRate(currentTx) else "—"}", color = DashboardGoldLight, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
            Text("ЖИВОЙ ГРАФИК", color = DashboardMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.45.sp)
        }
        Spacer(Modifier.height(9.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(78.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(DashboardBg)
                .padding(horizontal = 8.dp, vertical = 7.dp)
        ) {
            val maxValue = (rxHistory + txHistory).maxOrNull()?.coerceAtLeast(0.2f) ?: 1f
            for (gridLine in 0..2) {
                val y = size.height * gridLine / 2f
                drawLine(
                    color = Color.White.copy(alpha = 0.055f),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx()
                )
            }
            fun drawSeries(values: List<Float>, color: Color) {
                if (values.size < 2) return
                val path = Path()
                val stepX = size.width / (values.lastIndex.toFloat())
                values.forEachIndexed { index, value ->
                    val x = index * stepX
                    val y = size.height - (value.coerceAtLeast(0f) / maxValue) * size.height
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path = path, color = color, style = Stroke(width = 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
            }
            drawSeries(rxHistory, DashboardGreen)
            drawSeries(txHistory, DashboardGold)
        }
        Spacer(Modifier.height(7.dp))
        Text(
            "Всего передано  ↓ ${overview?.let { formatDashboardBytes(it.allTimeRxBytes) } ?: "—"}     ↑ ${overview?.let { formatDashboardBytes(it.allTimeTxBytes) } ?: "—"}",
            color = DashboardMuted,
            fontSize = 8.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SystemDetailsCard(overview: AdminOverview?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        DashboardSectionTitle(title = "Система и Control Plane")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SystemValue(label = "CPU", value = overview?.let { "${it.cpuCores} ядра" } ?: "—", modifier = Modifier.weight(1f))
            SystemValue(
                label = "ПАМЯТЬ GO",
                value = overview?.let { "${it.ramAllocMb.toInt()} / ${it.ramSysMb.toInt()} МБ" } ?: "—",
                modifier = Modifier.weight(1.3f)
            )
            SystemValue(label = "GOROUTINES", value = overview?.goroutines?.toString() ?: "—", modifier = Modifier.weight(1f))
        }
        overview?.let { info ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                EndpointLine(label = "UDP", value = info.publicEndpoint)
                if (info.publicTlsEndpoint.isNotBlank()) EndpointLine(label = "TLS", value = info.publicTlsEndpoint)
            }
        }
    }
}

@Composable
private fun SystemValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(DashboardRaised.copy(alpha = 0.62f))
            .padding(horizontal = 9.dp, vertical = 8.dp)
    ) {
        Text(label, color = DashboardMuted, fontSize = 7.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.35.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(value, color = DashboardText, fontSize = 9.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EndpointLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.fillMaxWidth()) {
        Text(label, color = DashboardGoldLight, fontSize = 8.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(27.dp))
        Text(value.ifBlank { "—" }, color = DashboardMuted, fontSize = 8.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DashboardSectionTitle(title: String) {
    Text(title, color = DashboardText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun DashboardAction(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    symbol: String,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Box(
            modifier = Modifier.size(29.dp).clip(RoundedCornerShape(9.dp)).background(DashboardGold.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center
        ) {
            Text(symbol, color = DashboardGoldLight, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = DashboardText, fontSize = 9.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = DashboardMuted, fontSize = 7.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TunnelSelfTestCard(serverUrl: String, token: String, api: AdminApiClient) {
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }

    fun runSelfTest(transport: String) {
        if (running) return
        running = true
        scope.launch {
            api.runSelfTest(serverUrl, token, transport)
                .onSuccess { status = it }
                .onFailure { status = "Ошибка: ${it.message ?: "проверка не выполнена"}" }
            running = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        DashboardSectionTitle("Самодиагностика туннеля")
        Spacer(Modifier.height(4.dp))
        Text("Проверка контрольных соединений сервера", color = DashboardMuted, fontSize = 9.sp)
        Spacer(Modifier.height(11.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { runSelfTest("udp") },
                enabled = !running,
                modifier = Modifier.weight(1f).height(40.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DashboardGold, contentColor = Color(0xFF17130A)),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text(if (running) "Проверка…" else "Проверить UDP", fontSize = 9.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = { runSelfTest("tls") },
                enabled = !running,
                modifier = Modifier.weight(1f).height(40.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text("Проверить TLS", color = DashboardGoldLight, fontSize = 9.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        if (status.isNotBlank()) {
            Spacer(Modifier.height(9.dp))
            Text(
                status,
                color = if (status.startsWith("Ошибка", ignoreCase = true)) DashboardRed else DashboardGreen,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun formatRevenue(value: Double): String =
    NumberFormat.getIntegerInstance(Locale("ru", "RU")).format(value.toLong()) + " ₽"

private fun formatTrafficRate(value: Float): String =
    String.format(Locale.US, "%.2f Мбит/с", value)

private fun formatDashboardUptime(seconds: Long): String {
    val days = seconds / 86_400
    val hours = (seconds % 86_400) / 3_600
    return if (days > 0) "${days}д ${hours}ч" else "${hours}ч ${(seconds % 3_600) / 60}м"
}

private fun formatDashboardBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes Б"
    val units = listOf("КБ", "МБ", "ГБ", "ТБ")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale("ru", "RU"), "%.1f %s", value, units[unit])
}
