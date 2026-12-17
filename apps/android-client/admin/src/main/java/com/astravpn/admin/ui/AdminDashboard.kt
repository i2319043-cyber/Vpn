package com.astravpn.admin.ui

import androidx.compose.animation.animateContentSize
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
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
private val DashboardRed = Color(0xFFFF7384)
private val DashboardText = Color(0xFFF4F3EF)
private val DashboardMuted = Color(0xFFABB3C1)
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
    api: AdminApiClient
) {
    val connected = overview != null && syncError.isBlank()
    val loading = overview == null && syncError.isBlank()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, top = 20.dp, end = 18.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item { DashboardHeader(connected = connected, loading = loading) }
        item { ServerHealthCard(overview = overview, syncError = syncError) }
        item { DashboardMetricsPanel(overview = overview, nodeCount = nodes.size) }
        item { TrafficCard(overview = overview, rxHistory = rxHistory, txHistory = txHistory) }
        item {
            DiagnosticsCard(
                overview = overview,
                serverUrl = serverUrl,
                token = token,
                api = api
            )
        }
    }
}

@Composable
private fun DashboardHeader(connected: Boolean, loading: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Панель управления", color = DashboardMuted, fontSize = 13.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                "Сводка",
                color = DashboardText,
                fontSize = 27.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.6).sp
            )
        }
        val color = when {
            connected -> DashboardGreen
            loading -> DashboardGold
            else -> DashboardRed
        }
        val label = when {
            connected -> "Онлайн"
            loading -> "Загрузка"
            else -> "Нет связи"
        }
        StatusBadge(label = label, color = color)
    }
}

@Composable
private fun StatusBadge(label: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.11f))
            .border(1.dp, color.copy(alpha = 0.20f), RoundedCornerShape(50))
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Text(label, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ServerHealthCard(overview: AdminOverview?, syncError: String) {
    val hasError = syncError.isNotBlank()
    val isReady = overview != null && !hasError
    val statusColor = when {
        hasError -> DashboardRed
        isReady -> DashboardGreen
        else -> DashboardGold
    }
    val title = when {
        hasError -> "Не удаётся связаться"
        isReady -> "Сервер работает"
        else -> "Проверяем соединение…"
    }
    val description = when {
        hasError -> syncError
        overview != null -> overview.serverName.ifBlank { "Control Plane доступен" }
        else -> "Получаем актуальное состояние Control Plane"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.linearGradient(
                    listOf(statusColor.copy(alpha = 0.15f), DashboardCard, DashboardCard)
                )
            )
            .border(1.dp, statusColor.copy(alpha = 0.22f), RoundedCornerShape(22.dp))
            .padding(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(statusColor.copy(alpha = 0.12f))
                    .border(1.dp, statusColor.copy(alpha = 0.20f), RoundedCornerShape(15.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (hasError) "!" else if (isReady) "✓" else "…",
                    color = statusColor,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    when {
                        hasError -> "Проверьте подключение"
                        isReady -> "Состояние сервера"
                        else -> "Синхронизация"
                    },
                    color = DashboardMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    title,
                    color = DashboardText,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    description,
                    color = DashboardMuted,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (overview != null) {
            Spacer(Modifier.height(16.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.08f)))
            Spacer(Modifier.height(13.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DashboardMeta(
                    modifier = Modifier.weight(1f),
                    label = "Время работы",
                    value = formatDashboardUptime(overview.uptimeSeconds)
                )
                Box(Modifier.width(1.dp).height(30.dp).background(DashboardBorder))
                DashboardMeta(
                    modifier = Modifier.weight(1f).padding(start = 14.dp),
                    label = "Хранилище",
                    value = overview.storageEngine.ifBlank { "—" }
                )
            }
        }
    }
}

@Composable
private fun DashboardMeta(modifier: Modifier = Modifier, label: String, value: String) {
    Column(modifier = modifier) {
        Text(label, color = DashboardMuted, fontSize = 11.sp)
        Spacer(Modifier.height(3.dp))
        Text(
            value,
            color = DashboardText,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DashboardMetricsPanel(overview: AdminOverview?, nodeCount: Int) {
    val revenue = overview?.let { formatRevenue(it.totalRevenueRub) } ?: "—"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(20.dp))
            .padding(17.dp)
    ) {
        Text("Ключевые показатели", color = DashboardText, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(11.dp))
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
            DashboardMetric(
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                label = "VPN-сессии",
                value = overview?.activeSessions?.toString() ?: "—",
                detail = "подключены сейчас",
                accent = DashboardGreen
            )
            Box(Modifier.width(1.dp).height(72.dp).background(DashboardBorder))
            DashboardMetric(
                modifier = Modifier.weight(1f).padding(start = 12.dp),
                label = "Активные клиенты",
                value = overview?.let { "${it.enabledPeers} / ${it.totalPeers}" } ?: "—",
                detail = "разрешённых ключей",
                accent = DashboardGoldLight
            )
        }
        Spacer(Modifier.height(13.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(DashboardBorder))
        Spacer(Modifier.height(13.dp))
        Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
            DashboardMetric(
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                label = "Выручка",
                value = revenue,
                detail = overview?.let { "${it.totalOrders} заказов" } ?: "—",
                accent = DashboardGold
            )
            Box(Modifier.width(1.dp).height(72.dp).background(DashboardBorder))
            DashboardMetric(
                modifier = Modifier.weight(1f).padding(start = 12.dp),
                label = "Узлы кластера",
                value = overview?.totalNodes?.toString() ?: nodeCount.takeIf { it > 0 }?.toString() ?: "—",
                detail = "зарегистрировано",
                accent = DashboardMuted
            )
        }
    }
}

@Composable
private fun DashboardMetric(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    detail: String,
    accent: Color
) {
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
            Text(
                label,
                color = DashboardMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            value,
            color = DashboardText,
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.35).sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            detail,
            color = DashboardMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TrafficCard(overview: AdminOverview?, rxHistory: List<Float>, txHistory: List<Float>) {
    val currentRx = rxHistory.lastOrNull() ?: 0f
    val currentTx = txHistory.lastOrNull() ?: 0f
    val receiveRate = if (overview != null) formatTrafficRate(currentRx) else "—"
    val transmitRate = if (overview != null) formatTrafficRate(currentTx) else "—"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(20.dp))
            .padding(17.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Трафик", color = DashboardText, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(2.dp))
                Text("Скорость соединения", color = DashboardMuted, fontSize = 12.sp)
            }
            Text("В реальном времени", color = DashboardMuted, fontSize = 10.sp)
        }
        Spacer(Modifier.height(13.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TrafficMetric(
                modifier = Modifier.weight(1f),
                label = "Входящий",
                value = receiveRate,
                direction = "↓",
                accent = DashboardGreen
            )
            Box(Modifier.width(1.dp).height(36.dp).background(DashboardBorder))
            TrafficMetric(
                modifier = Modifier.weight(1f).padding(start = 14.dp),
                label = "Исходящий",
                value = transmitRate,
                direction = "↑",
                accent = DashboardGoldLight
            )
        }
        Spacer(Modifier.height(13.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(94.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(DashboardBg)
                .padding(horizontal = 9.dp, vertical = 9.dp)
        ) {
            val maxValue = (rxHistory + txHistory).maxOrNull()?.coerceAtLeast(0.2f) ?: 1f
            for (gridLine in 0..2) {
                val y = size.height * gridLine / 2f
                drawLine(
                    color = Color.White.copy(alpha = 0.07f),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1.dp.toPx()
                )
            }
            fun drawSeries(values: List<Float>, color: Color) {
                if (values.size < 2) return
                val path = Path()
                val stepX = size.width / values.lastIndex.toFloat()
                values.forEachIndexed { index, value ->
                    val x = index * stepX
                    val y = size.height - (value.coerceAtLeast(0f) / maxValue) * size.height
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(width = 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
                )
            }
            drawSeries(rxHistory, DashboardGreen)
            drawSeries(txHistory, DashboardGold)
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Передано за всё время", color = DashboardMuted, fontSize = 11.sp)
            Text(
                "↓ ${overview?.let { formatDashboardBytes(it.allTimeRxBytes) } ?: "—"}   " +
                    "↑ ${overview?.let { formatDashboardBytes(it.allTimeTxBytes) } ?: "—"}",
                color = DashboardText,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TrafficMetric(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
    direction: String,
    accent: Color
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(direction, color = accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Column {
            Text(label, color = DashboardMuted, fontSize = 11.sp)
            Spacer(Modifier.height(2.dp))
            Text(value, color = DashboardText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
private fun DiagnosticsCard(
    overview: AdminOverview?,
    serverUrl: String,
    token: String,
    api: AdminApiClient
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(DashboardCard)
            .border(1.dp, DashboardBorder, RoundedCornerShape(20.dp))
            .animateContentSize()
            .padding(17.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Диагностика", color = DashboardText, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(2.dp))
                Text("Параметры системы и проверка туннеля", color = DashboardMuted, fontSize = 12.sp)
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(DashboardRaised),
                contentAlignment = Alignment.Center
            ) {
                Text(if (expanded) "−" else "+", color = DashboardGoldLight, fontSize = 20.sp, fontWeight = FontWeight.Medium)
            }
        }

        if (expanded) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(DashboardBorder))
            Spacer(Modifier.height(14.dp))
            SystemDetailsContent(overview = overview)
            Spacer(Modifier.height(16.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(DashboardBorder))
            Spacer(Modifier.height(15.dp))
            TunnelSelfTestContent(serverUrl = serverUrl, token = token, api = api)
        }
    }
}

@Composable
private fun SystemDetailsContent(overview: AdminOverview?) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Ресурсы сервера", color = DashboardText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.fillMaxWidth()) {
            SystemValue(
                label = "CPU",
                value = overview?.let { "${it.cpuCores} ядер" } ?: "—",
                modifier = Modifier.weight(0.9f)
            )
            SystemValue(
                label = "Память Go",
                value = overview?.let { "${it.ramAllocMb.toInt()} / ${it.ramSysMb.toInt()} МБ" } ?: "—",
                modifier = Modifier.weight(1.4f)
            )
            SystemValue(
                label = "Goroutines",
                value = overview?.goroutines?.toString() ?: "—",
                modifier = Modifier.weight(1f)
            )
        }
        overview?.let { info ->
            if (info.publicEndpoint.isNotBlank() || info.publicTlsEndpoint.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (info.publicEndpoint.isNotBlank()) EndpointLine(label = "UDP", value = info.publicEndpoint)
                    if (info.publicTlsEndpoint.isNotBlank()) EndpointLine(label = "TLS", value = info.publicTlsEndpoint)
                }
            }
        }
    }
}

@Composable
private fun SystemValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(DashboardRaised.copy(alpha = 0.72f))
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Text(label, color = DashboardMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(
            value,
            color = DashboardText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun EndpointLine(label: String, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(label, color = DashboardGoldLight, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(28.dp))
        Text(value.ifBlank { "—" }, color = DashboardMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TunnelSelfTestContent(serverUrl: String, token: String, api: AdminApiClient) {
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

    Column {
        Text("Проверка туннеля", color = DashboardText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(3.dp))
        Text("Проверьте контрольные соединения сервера", color = DashboardMuted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { runSelfTest("udp") },
                enabled = !running,
                modifier = Modifier.weight(1f).height(44.dp),
                colors = ButtonDefaults.buttonColors(containerColor = DashboardGold, contentColor = Color(0xFF17130A)),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(if (running) "Проверка…" else "Тест UDP", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = { runSelfTest("tls") },
                enabled = !running,
                modifier = Modifier.weight(1f).height(44.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text("Тест TLS", color = DashboardGoldLight, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        if (status.isNotBlank()) {
            Spacer(Modifier.height(11.dp))
            Text(
                status,
                color = if (status.startsWith("Ошибка", ignoreCase = true)) DashboardRed else DashboardGreen,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun formatRevenue(value: Double): String =
    NumberFormat.getIntegerInstance(Locale("ru", "RU")).format(value.toLong()) + " ₽"

private fun formatTrafficRate(value: Float): String =
    String.format(Locale("ru", "RU"), "%.2f Мбит/с", value)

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
