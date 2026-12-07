package com.astravpn.client.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val iconBitmap: ImageBitmap?
)

private fun drawableToImageBitmap(drawable: Drawable?, sizePx: Int = 96): ImageBitmap? {
    if (drawable == null) return null
    return runCatching {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap.asImageBitmap()
        }
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        bmp.asImageBitmap()
    }.getOrNull()
}

/**
 * Queries non-system apps with their real Android launcher icons so the user can visually pick
 * banking, taxi, delivery, and government apps for Split Tunneling.
 */
fun loadUserInstalledApps(context: Context): List<InstalledAppEntry> {
    val pm = context.packageManager
    return pm.getInstalledApplications(PackageManager.GET_META_DATA)
        .filter { app ->
            (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && app.packageName != context.packageName
        }
        .map { app ->
            InstalledAppEntry(
                packageName = app.packageName,
                label = pm.getApplicationLabel(app).toString(),
                iconBitmap = drawableToImageBitmap(runCatching { pm.getApplicationIcon(app) }.getOrNull())
            )
        }
        .sortedBy { it.label.lowercase() }
}

/**
 * Launches Google Play Services QR Code Scanner to scan `astra-sub://host/sub_...`
 * or `sub_...` or `astra://...` directly from the Admin Panel or Telegram Bot.
 */
fun scanSubscriptionQrCode(
    context: Context,
    onResult: (controlPlaneUrl: String?, tokenOrUri: String) -> Unit,
    onError: (String) -> Unit
) {
    val options = GmsBarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .enableAutoZoom()
        .build()

    val scanner = GmsBarcodeScanning.getClient(context, options)
    scanner.startScan()
        .addOnSuccessListener { barcode ->
            val raw = barcode.rawValue?.trim().orEmpty()
            parseDeepLinkOrToken(raw, onResult)
        }
        .addOnFailureListener { e ->
            onError(e.message ?: "Сканирование отменено")
        }
}

fun parseDeepLinkOrToken(
    raw: String,
    onResult: (controlPlaneUrl: String?, tokenOrUri: String) -> Unit
) {
    // 1. Telegram bot 1-tap link: astravpn://connect?server=https://vpn.example.com&token=sub_xxx
    val lower = raw.lowercase()
    if (lower.startsWith("astravpn://connect") || lower.startsWith("astravpn-lab://connect")) {
        val parsed = android.net.Uri.parse(raw)
        val srv = parsed.getQueryParameter("server") ?: parsed.getQueryParameter("host")
        val tok = parsed.getQueryParameter("token") ?: parsed.getQueryParameter("key")
            ?: parsed.getQueryParameter("sub")
        if (!tok.isNullOrBlank()) {
            onResult(srv, tok)
            return
        }
    }

    // 2. Operator web page: https://vpn.example.com/connect/sub_xxx
    if (lower.startsWith("http://") || lower.startsWith("https://")) {
        val parsed = android.net.Uri.parse(raw)
        val path = parsed.path.orEmpty()
        val marker = "/connect/"
        val idx = path.indexOf(marker)
        if (idx >= 0) {
            val tok = path.substring(idx + marker.length).trim('/')
            if (tok.isNotBlank()) {
                onResult(parsed.scheme + "://" + parsed.host + if (parsed.port > 0) ":${parsed.port}" else "", tok)
                return
            }
        }
    }

    if (raw.startsWith("astra-sub://")) {
        val withoutScheme = raw.removePrefix("astra-sub://")
        val slashIdx = withoutScheme.lastIndexOf('/')
        if (slashIdx > 0) {
            val host = withoutScheme.substring(0, slashIdx)
            val tok = withoutScheme.substring(slashIdx + 1)
            val isLocalOrPort = host.contains(":") ||
                host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")
            val scheme = if (isLocalOrPort) "http" else "https"
            onResult("$scheme://$host", tok)
            return
        }
    }
    onResult(null, raw)
}

@Composable
fun SplitTunnelingDialog(
    installedApps: List<InstalledAppEntry>,
    excludedPackages: Set<String>,
    onlySelected: Boolean,
    onTogglePackage: (String) -> Unit,
    onApplyRuPreset: () -> Unit,
    onToggleOnlySelected: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(installedApps, search) {
        if (search.isBlank()) installedApps
        else installedApps.filter {
            it.label.contains(search, ignoreCase = true) ||
                it.packageName.contains(search, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0B1222),
        title = {
            Column {
                Text("Раздельное туннелирование", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    if (onlySelected) {
                        "Через VPN идут только отмеченные приложения. Остальные — напрямую, мимо туннеля"
                    } else {
                        "Отмеченные приложения (банки, такси, Госуслуги) работают напрямую, мимо VPN"
                    },
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
            }
        },
        text = {
            Column(modifier = Modifier.height(430.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF111A2E))
                        .border(1.dp, Color(0x3322D3EE), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Только выбранные через VPN",
                            color = Color.White,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            if (onlySelected) "Включено: остальные приложения идут напрямую" else "Выключено: VPN для всех, кроме отмеченных",
                            color = Color(0xFF64748B),
                            fontSize = 10.sp,
                            maxLines = 2
                        )
                    }
                    Switch(
                        checked = onlySelected,
                        onCheckedChange = onToggleOnlySelected,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF050811),
                            checkedTrackColor = Color(0xFF22D3EE)
                        )
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onApplyRuPreset,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1D4ED8)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "🇷🇺 Пресет РФ в 1 тап",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Сбер, Т-Банк, ВТБ, Альфа, Госуслуги, Яндекс Go, Ozon, Wildberries, VK, Авито и операторы",
                    color = Color(0xFF64748B),
                    fontSize = 10.sp,
                    maxLines = 2
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    if (onlySelected) "ПРИЛОЖЕНИЯ ЧЕРЕЗ VPN" else "ПРИЛОЖЕНИЯ МИМО VPN",
                    color = Color(0xFF22D3EE),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp,
                    modifier = Modifier.padding(bottom = 5.dp)
                )
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Поиск приложения", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                if (filtered.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Приложения не найдены", color = Color(0xFF64748B), fontSize = 13.sp)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(filtered, key = { it.packageName }) { app ->
                            val checked = excludedPackages.contains(app.packageName)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (checked) Color(0x2206B6D4) else Color(0xFF111A2E))
                                    .border(
                                        width = 1.dp,
                                        color = if (checked) Color(0x6622D3EE) else Color(0x2294A3B8),
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                    .clickable { onTogglePackage(app.packageName) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (app.iconBitmap != null) {
                                    Image(
                                        bitmap = app.iconBitmap,
                                        contentDescription = app.label,
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(Color(0xFF1E293B)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(app.label.take(1).uppercase(), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                                    }
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                    Text(app.packageName, color = Color(0xFF64748B), fontSize = 11.sp, maxLines = 1)
                                }
                                Switch(
                                    checked = checked,
                                    onCheckedChange = { onTogglePackage(app.packageName) },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color(0xFF050811),
                                        checkedTrackColor = Color(0xFF22D3EE)
                                    )
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF06B6D4))
            ) {
                Text(
                    "Сохранить (${excludedPackages.size})",
                    color = Color(0xFF041019),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    )
}
