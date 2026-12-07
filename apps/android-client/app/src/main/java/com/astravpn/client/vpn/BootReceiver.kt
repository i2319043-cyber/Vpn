package com.astravpn.client.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.astravpn.client.data.ClientPreferences

/**
 * Automatically brings up the AstraVPN tunnel after an Android phone reboot
 * when the user has enabled "Автозапуск при включении телефона".
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        if (act != Intent.ACTION_BOOT_COMPLETED && act != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val prefs = ClientPreferences(context)
        if (!prefs.autoStartOnBoot) return

        val savedUri = prefs.lastAstraUri.ifBlank {
            if (prefs.subToken.startsWith("astra://")) prefs.subToken else ""
        }
        if (savedUri.isBlank() || VpnService.prepare(context) != null) return

        val startIntent = Intent(context, AstraVpnService::class.java).apply {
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
        context.startForegroundService(startIntent)
    }
}
