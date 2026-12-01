package com.astravpn.client.ui

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.client.data.SubscriptionManifest
import com.astravpn.client.data.SubscriptionRepository
import com.astravpn.client.data.VpnNodeItem
import com.astravpn.client.vpn.AstraVpnService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deepLinkUri = intent?.data?.toString()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                AstraVpnAppScreen(initialDeepLink = deepLinkUri)
            }
        }
    }
}

@Composable
fun AstraVpnAppScreen(initialDeepLink: String?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { SubscriptionRepository() }
    val tunnelStats by AstraVpnService.runtimeState.collectAsState()

    var controlPlaneUrl by remember { mutableStateOf("https://vpn.yourdomain.com") }
    var subToken by remember { mutableStateOf(initialDeepLink ?: "") }
    var manifest by remember { mutableStateOf<SubscriptionManifest?>(null) }
    var selectedNode by remember { mutableStateOf<VpnNodeItem?>(null) }
    var transportMode by remember { mutableStateOf("auto") } // "auto" (UDP -> TLS 443), "udp", "tls"
    var killSwitchEnabled by remember { mutableStateOf(true) }
    var excludedApps by remember { mutableStateOf(setOf<String>()) }
    var showSplitDialog by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val installedApps = remember { loadUserInstalledApps(context) }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val uri = selectedNode?.astraUri ?: subToken
            startVpnService(context, uri, transportMode, killSwitchEnabled, excludedApps)
        }
    }

    val isConnected = tunnelStats.state == "CONNECTED"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("AstraVPN", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = if (isConnected) "Защищено · ${tunnelStats.detail}" else "Туннель отключён",
                    color = if (isConnected) Color(0xFF34D399) else Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
            }
            OutlinedButton(onClick = { showSplitDialog = true }) {
                Text("Приложения (${excludedApps.size})", fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Big Connect / Disconnect Power Orb
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(152.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        if (isConnected) listOf(Color(0xFF059669), Color(0xFF10B981))
                        else listOf(Color(0xFF1D4ED8), Color(0xFF06B6D4))
                    )
                )
                .clickable {
                    if (isConnected) {
                        val stop = Intent(context, AstraVpnService::class.java).apply {
                            action = AstraVpnService.ACTION_DISCONNECT
                        }
                        context.startService(stop)
                    } else {
                        val targetUri = selectedNode?.astraUri
                            ?: if (subToken.startsWith("astra://")) subToken else null
                        if (targetUri == null) {
                            errorText = "Сначала активируйте подписку sub_... или сканируйте QR"
                            return@clickable
                        }
                        val prep = VpnService.prepare(context)
                        if (prep != null) {
                            vpnPermissionLauncher.launch(prep)
                        } else {
                            startVpnService(context, targetUri, transportMode, killSwitchEnabled, excludedApps)
                        }
                    }
                }
        ) {
            Text(
                text = if (isConnected) "СТОП" else "ПУСК",
                color = Color.White,
                fontSize = 21.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Dual-Transport Selector + Kill Switch Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("auto" to "Auto (UDP+TLS)", "udp" to "UDP", "tls" to "TLS 443").forEach { (mode, title) ->
                    FilterChip(
                        selected = transportMode == mode,
                        onClick = { transportMode = mode },
                        label = { Text(title, fontSize = 11.sp) }
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Kill Switch", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Spacer(modifier = Modifier.width(4.dp))
                Switch(checked = killSwitchEnabled, onCheckedChange = { killSwitchEnabled = it })
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Control Plane server URL field (automatically filled if user scans QR code)
        OutlinedTextField(
            value = controlPlaneUrl,
            onValueChange = { controlPlaneUrl = it },
            label = { Text("Адрес сервера (https://домен или http://IP:8080)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Subscription & QR Scanner row
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = subToken,
                onValueChange = { subToken = it },
                label = { Text("Код sub_... или astra://") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            OutlinedButton(onClick = {
                scanSubscriptionQrCode(
                    context = context,
                    onResult = { scannedHost, tok ->
                        if (scannedHost != null) controlPlaneUrl = scannedHost
                        subToken = tok
                    },
                    onError = { err -> errorText = err }
                )
            }) {
                Text("QR")
            }
            Spacer(modifier = Modifier.width(6.dp))
            Button(onClick = {
                errorText = null
                scope.launch {
                    repo.loadSubscription(controlPlaneUrl, subToken)
                        .onSuccess { loaded ->
                            manifest = loaded
                            selectedNode = loaded.nodes.firstOrNull { it.id == loaded.recommendedNodeId }
                                ?: loaded.nodes.firstOrNull()
                        }
                        .onFailure { err -> errorText = err.message }
                }
            }) {
                Text("Войти")
            }
        }

        errorText?.let {
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = it, color = Color(0xFFF87171), fontSize = 12.sp)
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Multi-country Server Selector
        manifest?.let { sub ->
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(sub.nodes) { node ->
                    val isSelected = selectedNode?.id == node.id
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) Color(0xFF1E293B) else Color(0xFF111827),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable { selectedNode = node }
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(node.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                                Text("${node.region} · Нагрузка ${node.loadPercent}%", color = Color(0xFF94A3B8), fontSize = 12.sp)
                            }
                            Text("${node.latencyMs} ms", color = Color(0xFF60A5FA), fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }

    if (showSplitDialog) {
        SplitTunnelingDialog(
            installedApps = installedApps,
            excludedPackages = excludedApps,
            onTogglePackage = { pkg ->
                excludedApps = if (excludedApps.contains(pkg)) excludedApps - pkg else excludedApps + pkg
            },
            onDismiss = { showSplitDialog = false }
        )
    }
}

private fun startVpnService(
    context: android.content.Context,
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
