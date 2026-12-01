package com.astravpn.client.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

data class InstalledAppEntry(
    val packageName: String,
    val label: String
)

/**
 * Queries non-system launcher apps on the Android phone so the user can exclude
 * banking / local taxi / delivery apps from the VPN tunnel (Per-App Split Tunneling).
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
                label = pm.getApplicationLabel(app).toString()
            )
        }
        .sortedBy { it.label.lowercase() }
}

/**
 * Launches Google Play Services QR Code Scanner to scan `sub_...` or `astra-sub://host/sub_...`
 * or `astra://...` directly from the Admin Panel or Telegram Bot.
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
            if (raw.startsWith("astra-sub://")) {
                // Format: astra-sub://host:port/sub_xxxx
                val withoutScheme = raw.removePrefix("astra-sub://")
                val slashIdx = withoutScheme.lastIndexOf('/')
                if (slashIdx > 0) {
                    val host = withoutScheme.substring(0, slashIdx)
                    val tok = withoutScheme.substring(slashIdx + 1)
                    val scheme = if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) "http" else "https"
                    onResult("$scheme://$host", tok)
                    return@addOnSuccessListener
                }
            }
            onResult(null, raw)
        }
        .addOnFailureListener { e ->
            onError(e.message ?: "QR scan canceled")
        }
}

@Composable
fun SplitTunnelingDialog(
    installedApps: List<InstalledAppEntry>,
    excludedPackages: Set<String>,
    onTogglePackage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(installedApps, search) {
        if (search.isBlank()) installedApps
        else installedApps.filter {
            it.label.contains(search, ignoreCase = true) || it.packageName.contains(search, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF111827),
        title = {
            Text("Раздельное туннелирование", color = Color.White, fontWeight = FontWeight.Bold)
        },
        text = {
            Column(modifier = Modifier.height(380.dp)) {
                Text(
                    "Отмеченные приложения (банки, Госуслуги, такси) будут работать напрямую МИМО VPN:",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Поиск приложения...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(filtered) { app ->
                        val checked = excludedPackages.contains(app.packageName)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTogglePackage(app.packageName) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text(app.packageName, color = Color(0xFF64748B), fontSize = 11.sp)
                            }
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { onTogglePackage(app.packageName) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Готово (${excludedPackages.size})")
            }
        }
    )
}
