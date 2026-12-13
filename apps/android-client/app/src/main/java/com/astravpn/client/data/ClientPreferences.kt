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

    // Lab keeps independent subscriptions, cached nodes and connection endpoints. The active
    // profile remains in the legacy keys so the VPN service and boot receiver use it unchanged.
    private val labProfileKeys = listOf(
        "control_plane_url", "sub_token", "selected_node_id", "last_astra_uri",
        "cached_manifest_json", "cached_ws_endpoint", "cached_plan_name", "cached_plan_is_trial",
        "cached_traffic_used", "cached_traffic_limit", "cached_traffic_reset", "last_sync_at",
        "favorite_node_ids", "support_telegram"
    )

    fun initLabServer(): String {
        val saved = prefs.getString("lab_active_server", null)
        if (saved == "main" || saved == "github") return saved
        // Migration: keep the existing configuration with the server it belongs to.
        val url = controlPlaneUrl.lowercase()
        val cached = cachedManifestJson.lowercase()
        val demo = url.contains("trycloudflare.com") || url.contains("lhr.life") ||
            url.contains("pinggy.link") || url.contains("pinggy-free.link") || url.contains("pinggy.net") || url.contains("serveo") ||
            cached.contains("cloud live server (github")
        val active = if (demo) "github" else "main"
        prefs.edit().putString("lab_active_server", active).apply()
        return active
    }

    fun switchLabServer(target: String) {
        require(target == "main" || target == "github")
        val previous = initLabServer()
        if (previous == target) return
        val all = prefs.all
        val edit = prefs.edit()
        fun copyValue(key: String, value: Any?) {
            when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Long -> edit.putLong(key, value)
                is Int -> edit.putInt(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> edit.remove(key)
            }
        }
        for (key in labProfileKeys) {
            copyValue("lab_${previous}_$key", all[key])
            copyValue(key, all["lab_${target}_$key"])
        }
        edit.putString("lab_active_server", target).apply()
    }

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

    /**
     * Control Plane origin. When the commercial APK was built with
     * `-PastraControlPlaneUrl=https://vpn.example.com`, that domain is used until the user
     * overrides it (e.g. by a Telegram 1-tap link pointing at another server).
     */
    var controlPlaneUrl: String
        get() {
            val saved = prefs.getString("control_plane_url", "") ?: ""
            if (saved.isNotBlank()) return saved
            return com.astravpn.client.BuildConfig.DEFAULT_CONTROL_PLANE_URL
        }
        set(value) = prefs.edit().putString("control_plane_url", value.trim()).apply()

    /** Last successful sync — lets the plan/traffic badge render before the network answers. */
    var cachedPlanName: String
        get() = prefs.getString("cached_plan_name", "") ?: ""
        set(value) = prefs.edit().putString("cached_plan_name", value.trim()).apply()

    /**
     * Last successfully loaded manifest JSON. Without this the Locations tab rendered
     * "Подписка ещё не подключена" whenever the first sync after a cold start failed,
     * even though the tunnel itself was up and the key was valid.
     */
    var cachedManifestJson: String
        get() = prefs.getString("cached_manifest_json", "") ?: ""
        set(value) = prefs.edit().putString("cached_manifest_json", value).apply()

    /** When the manifest was last confirmed by the server (0 = never). */
    var lastSyncAtMillis: Long
        get() = prefs.getLong("last_sync_at", 0L)
        set(value) = prefs.edit().putLong("last_sync_at", value).apply()

    var cachedPlanIsTrial: Boolean
        get() = prefs.getBoolean("cached_plan_is_trial", false)
        set(value) = prefs.edit().putBoolean("cached_plan_is_trial", value).apply()

    var cachedTrafficUsedBytes: Long
        get() = prefs.getLong("cached_traffic_used", 0L)
        set(value) = prefs.edit().putLong("cached_traffic_used", value).apply()

    var cachedTrafficLimitBytes: Long
        get() = prefs.getLong("cached_traffic_limit", 0L)
        set(value) = prefs.edit().putLong("cached_traffic_limit", value).apply()

    var cachedTrafficResetAt: String
        get() = prefs.getString("cached_traffic_reset", "") ?: ""
        set(value) = prefs.edit().putString("cached_traffic_reset", value.trim()).apply()

    var subToken: String
        get() = prefs.getString("sub_token", "") ?: ""
        set(value) = prefs.edit().putString("sub_token", value.trim()).apply()

    var selectedNodeId: String
        get() = prefs.getString("selected_node_id", "") ?: ""
        set(value) = prefs.edit().putString("selected_node_id", value).apply()

    /** Persistent server favorites, scoped to the active Lab profile when applicable. */
    var favoriteNodeIds: Set<String>
        get() = prefs.getStringSet("favorite_node_ids", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("favorite_node_ids", HashSet(value)).apply()

    /** Disables the decorative cube tumble without delaying the immediate VPN action. */
    var diceAnimationEnabled: Boolean
        get() = prefs.getBoolean("dice_animation_enabled", true)
        set(value) = prefs.edit().putBoolean("dice_animation_enabled", value).apply()

    var lastAstraUri: String
        get() = prefs.getString("last_astra_uri", "") ?: ""
        set(value) = prefs.edit().putString("last_astra_uri", value.trim()).apply()

    var transportMode: String
        get() = prefs.getString("transport_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("transport_mode", value).apply()

    /**
     * Stealth WebSocket tunnel advertised by the Control Plane (wss://host/ws/<random>).
     * Cached so the fallback still works when the manifest cannot be refreshed at connect time.
     */
    var cachedWsEndpoint: String
        get() = prefs.getString("cached_ws_endpoint", "") ?: ""
        set(value) = prefs.edit().putString("cached_ws_endpoint", value.trim()).apply()

    /** Blocks all VPN start entry points when a GitHub mirror returned a hard WSS failure. */
    var githubDemoWssBlocked: Boolean
        get() = prefs.getBoolean("github_demo_wss_blocked", true)
        set(value) = prefs.edit().putBoolean("github_demo_wss_blocked", value).apply()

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

    /**
     * Split-tunnel policy. `false` (default) = everything goes through the tunnel and the
     * selected apps bypass it. `true` = the tunnel carries *only* the selected apps (banking
     * apps stay direct, everything else is protected / blocks carrier DPI).
     */
    var splitOnlySelected: Boolean
        get() = prefs.getBoolean("split_only_selected", false)
        set(value) = prefs.edit().putBoolean("split_only_selected", value).apply()

    /**
     * Separate selection for allow-list mode. Without it, flipping the switch would silently
     * reinterpret the user's banking bypass list as "the only apps to protect".
     */
    var allowedApps: Set<String>
        get() = prefs.getStringSet("allowed_apps", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("allowed_apps", value).apply()

    var excludedApps: Set<String>
        get() = prefs.getStringSet("excluded_apps", emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet("excluded_apps", HashSet(value)).apply()
}
