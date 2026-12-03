package com.astravpn.client.data

import android.content.Context
import android.os.Build
import java.util.UUID

/**
 * Persists the user's server URL, subscription token, chosen country node, last active astra:// URI,
 * transport mode, Kill Switch, Auto-Start on Boot, hardware device ID, and Split Tunneling apps.
 */
class ClientPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("astravpn_client_prefs", Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            val existing = prefs.getString("device_id", null)
            if (!existing.isNullOrBlank()) return existing
            val generated = "and_" + UUID.randomUUID().toString().replace("-", "").take(16)
            prefs.edit().putString("device_id", generated).apply()
            return generated
        }

    val deviceName: String
        get() = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

    var controlPlaneUrl: String
        get() = prefs.getString("control_plane_url", "") ?: ""
        set(value) = prefs.edit().putString("control_plane_url", value.trim()).apply()

    var subToken: String
        get() = prefs.getString("sub_token", "") ?: ""
        set(value) = prefs.edit().putString("sub_token", value.trim()).apply()

    var selectedNodeId: String
        get() = prefs.getString("selected_node_id", "") ?: ""
        set(value) = prefs.edit().putString("selected_node_id", value).apply()

    var lastAstraUri: String
        get() = prefs.getString("last_astra_uri", "") ?: ""
        set(value) = prefs.edit().putString("last_astra_uri", value.trim()).apply()

    var transportMode: String
        get() = prefs.getString("transport_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("transport_mode", value).apply()

    var killSwitch: Boolean
        get() = prefs.getBoolean("kill_switch", true)
        set(value) = prefs.edit().putBoolean("kill_switch", value).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_boot", false)
        set(value) = prefs.edit().putBoolean("auto_start_boot", value).apply()

    /** Last known support/renewal Telegram link, cached so it still works offline. */
    var supportTelegram: String
        get() = prefs.getString("support_telegram", "") ?: ""
        set(value) = prefs.edit().putString("support_telegram", value.trim()).apply()

    var excludedApps: Set<String>
        get() = prefs.getStringSet("excluded_apps", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("excluded_apps", HashSet(value)).apply()
}
