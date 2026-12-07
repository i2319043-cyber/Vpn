package com.astravpn.client.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.astravpn.client.data.ClientPreferences
import com.astravpn.client.ui.MainActivity
import kotlinx.coroutines.*

/**
 * Adds a 1-swipe "AstraVPN" tile directly into the Android Notification Shade (Quick Settings),
 * next to Wi-Fi and Flashlight, so users can toggle VPN without opening the app.
 */
class AstraTileService : TileService() {

    private var tileScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        syncTileVisualState(AstraVpnService.runtimeState.value.state == "CONNECTED")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        tileScope = scope
        scope.launch {
            AstraVpnService.runtimeState.collect { st ->
                syncTileVisualState(st.state == "CONNECTED")
            }
        }
    }

    override fun onStopListening() {
        tileScope?.cancel()
        tileScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val isConnected = AstraVpnService.runtimeState.value.state == "CONNECTED"
        if (isConnected) {
            val stopIntent = Intent(this, AstraVpnService::class.java).apply {
                action = AstraVpnService.ACTION_DISCONNECT
            }
            startService(stopIntent)
            syncTileVisualState(false)
            return
        }

        val prefs = ClientPreferences(this)
        val savedUri = prefs.lastAstraUri.ifBlank {
            if (prefs.subToken.startsWith("astra://")) prefs.subToken else ""
        }

        // If VPN permission hasn't been granted yet or no profile is saved, open MainActivity
        if (savedUri.isBlank() || VpnService.prepare(this) != null) {
            openMainActivityFromTile()
            return
        }

        val startIntent = Intent(this, AstraVpnService::class.java).apply {
            action = AstraVpnService.ACTION_CONNECT
            putExtra(AstraVpnService.EXTRA_ASTRA_URI, savedUri)
            putExtra(AstraVpnService.EXTRA_TRANSPORT_MODE, prefs.transportMode)
            putExtra(AstraVpnService.EXTRA_KILL_SWITCH, prefs.killSwitch)
            putStringArrayListExtra(
                AstraVpnService.EXTRA_SPLIT_APPS,
                ArrayList(if (prefs.splitOnlySelected) prefs.allowedApps else prefs.excludedApps)
            )
            putExtra(AstraVpnService.EXTRA_SPLIT_ALLOWLIST, prefs.splitOnlySelected)
        }
        startForegroundService(startIntent)
        syncTileVisualState(true)
    }

    private fun openMainActivityFromTile() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(openIntent)
        }
    }

    private fun syncTileVisualState(connected: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "AstraVPN"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (connected) "Защищено" else "Отключён"
        }
        tile.updateTile()
    }
}
