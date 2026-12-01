package com.astravpn.client.data

import android.content.Context

/**
 * Persists the user's server URL, subscription token, chosen country node, transport mode,
 * Kill Switch, and Per-App Split Tunneling exclusions on the Android device.
 */
class ClientPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("astravpn_client_prefs", Context.MODE_PRIVATE)

    var controlPlaneUrl: String
        get() = prefs.getString("control_plane_url", "") ?: ""
        set(value) = prefs.edit().putString("control_plane_url", value.trim()).apply()

    var subToken: String
        get() = prefs.getString("sub_token", "") ?: ""
        set(value) = prefs.edit().putString("sub_token", value.trim()).apply()

    var selectedNodeId: String
        get() = prefs.getString("selected_node_id", "") ?: ""
        set(value) = prefs.edit().putString("selected_node_id", value).apply()

    var transportMode: String
        get() = prefs.getString("transport_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("transport_mode", value).apply()

    var killSwitch: Boolean
        get() = prefs.getBoolean("kill_switch", true)
        set(value) = prefs.edit().putBoolean("kill_switch", value).apply()

    var excludedApps: Set<String>
        get() = prefs.getStringSet("excluded_apps", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("excluded_apps", HashSet(value)).apply()
}
