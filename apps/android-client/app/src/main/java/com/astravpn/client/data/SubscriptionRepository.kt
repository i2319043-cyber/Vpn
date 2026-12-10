package com.astravpn.client.data

import com.astravpn.client.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobilecore.Mobilecore
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class VpnNodeItem(
    val id: String,
    val name: String,
    val region: String,
    val countryCode: String,
    val status: String,
    val loadPercent: Int,
    val latencyMs: Int,
    val astraUri: String,
    val udpEndpoint: String = "",
    val tlsEndpoint: String = ""
)

data class AppUpdateMetadata(
    val latestVersionCode: Int,
    val latestVersionName: String,
    val apkDownloadUrl: String,
    val releaseNotes: String
)

data class BoundDeviceItem(
    val deviceId: String,
    val deviceName: String,
    val appVersion: String
)

data class SubscriptionManifest(
    val subscriptionToken: String,
    val userName: String,
    val allowed: Boolean,
    val blockReason: String,
    val assignedIp: String,
    val trafficUsedBytes: Long,
    val trafficLimitBytes: Long,
    val trafficResetAt: String = "",
    val planId: String = "",
    val planName: String = "",
    val planIsTrial: Boolean = false,
    val maxDevices: Int,
    val devicesUsed: Int,
    val devices: List<BoundDeviceItem>,
    val appUpdate: AppUpdateMetadata?,
    val recommendedNodeId: String,
    val nodes: List<VpnNodeItem>,
    /** Stealth WebSocket tunnel (wss://host/ws/<random>) — last-resort DPI bypass. */
    val wsEndpoint: String = "",
    val expiresAt: String = "",
    val blockReasonRaw: String = "",
    val botRenewUrl: String = "",
    val supportUrl: String = "",
    val privacyUrl: String = ""
)

class SubscriptionRepository {

    companion object {
        // Built from BuildConfig, NOT typed by hand: a hard-coded code here drifts from
        // versionCode in build.gradle.kts and the app starts treating ITSELF as outdated —
        // which is exactly how "update to the version you already have" appeared in the UI.
        @JvmField
        val APP_VERSION_CODE: Int = BuildConfig.VERSION_CODE

        @JvmField
        val APP_VERSION_NAME: String = BuildConfig.VERSION_NAME
    }

    suspend fun discoverLiveCloudDemo(): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            // This mutable GitHub Release asset is replaced while Actions starts/restarts the
            // demo. A stable URL can leave the app polling a cached inactive/old payload, so
            // bypass both HttpURLConnection and CDN caches on every discovery attempt.
            val cacheBuster = System.currentTimeMillis()
            val endpointUrl = "https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/live-demo-endpoint.json?nocache=$cacheBuster"
            var cur = endpointUrl
            var redirects = 0
            var conn: HttpURLConnection
            while (true) {
                conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
                    setRequestProperty("Pragma", "no-cache")
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val c = conn.responseCode
                if (c in 301..308 && redirects < 5) {
                    cur = conn.getHeaderField("Location") ?: break
                    redirects++
                } else break
            }
            if (conn.responseCode != 200) {
                throw IllegalStateException("Облачный демо-сервер сейчас перезапускается (HTTP ${conn.responseCode})")
            }
            val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            if (!j.optBoolean("active", true)) {
                throw IllegalStateException("Облачный демо-сервер сейчас выключен — попробуйте позже")
            }
            val candidates = mutableListOf<String>()
            val urlsArr = j.optJSONArray("mirror_urls")
            if (urlsArr != null) {
                for (i in 0 until urlsArr.length()) {
                    val u = urlsArr.optString(i).trim()
                    if (u.isNotEmpty() && !u.contains("console.serveo.net") && !candidates.contains(u)) candidates.add(u)
                }
            }
            listOf(j.optString("live_url"), j.optString("pinggy_url"), j.optString("serveo_url"), j.optString("backup_url")).forEach { u ->
                val clean = u.trim()
                if (clean.isNotEmpty() && !clean.contains("console.serveo.net") && !candidates.contains(clean)) candidates.add(clean)
            }
            // Prefer non-Cloudflare tunnels (lhr.life / pinggy.link / serveousercontent) over trycloudflare.com on RU mobile LTE
            val ordered = candidates.sortedBy { if (it.contains("trycloudflare.com")) 1 else 0 }
            val subTok = j.optString("demo_sub_token")

            val reachable = ordered.firstOrNull { candidate ->
                runCatching {
                    val probe = (URL("$candidate/api/auth/status").openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Accept", "application/json")
                        connectTimeout = 4500
                        readTimeout = 4500
                    }
                    if (probe.responseCode != 200) return@runCatching false
                    val body = probe.inputStream.bufferedReader().use { it.readText() }
                    // Tunnel providers may answer 200 with an HTML interstitial page
                    // ("Continue to Site"), so confirm we really reached an AstraVPN server.
                    body.trimStart().startsWith("{") && JSONObject(body).has("authenticated")
                }.getOrDefault(false)
            }

            if (reachable.isNullOrBlank()) {
                throw IllegalStateException("Временный облачный демо-сервер сейчас недоступен в сети оператора")
            }
            if (subTok.isBlank()) {
                throw IllegalStateException("Данные облачного демо-сервера не полные")
            }
            reachable to subTok
        }
    }

    private fun normalizeUrl(controlPlaneUrl: String): String {
        val trimmed = controlPlaneUrl.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    /**
     * Fetches the multi-server subscription manifest directly over Android's native HTTPS stack
     * (using carrier/Wi-Fi DNS & Private DNS without Go /etc/resolv.conf issues).
     */
    suspend fun loadSubscription(
        controlPlaneUrl: String,
        subToken: String,
        deviceId: String = "",
        deviceName: String = ""
    ): Result<SubscriptionManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeUrl(controlPlaneUrl).trimEnd('/')
                val tok = java.net.URLEncoder.encode(subToken.trim(), "UTF-8")
                val qp = buildList {
                    if (deviceId.isNotBlank()) {
                        add("device_id=" + java.net.URLEncoder.encode(deviceId.trim(), "UTF-8"))
                        add("platform=android")
                    }
                    if (deviceName.isNotBlank()) {
                        add("device_name=" + java.net.URLEncoder.encode(deviceName.trim(), "UTF-8"))
                    }
                    add("app_version=" + java.net.URLEncoder.encode(APP_VERSION_NAME, "UTF-8"))
                }.joinToString("&")
                val fullUrl = "$base/api/client/v1/subscription/$tok?$qp"
                val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawJson = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val errMsg = runCatching { JSONObject(rawJson).optString("error") }.getOrDefault("")
                        .ifBlank { "HTTP $code: $rawJson" }
                    throw IllegalStateException(errMsg)
                }
                lastRawManifestJson = rawJson
                parseManifestJson(rawJson)
            }
        }

    /**
     * Raw JSON of the most recent successful [loadSubscription]. Cached by the UI so a cold
     * start without network still renders the server list instead of claiming the
     * subscription does not exist.
     */
    @Volatile
    var lastRawManifestJson: String = ""
        private set

    /** Rebuilds a manifest from a previously cached JSON payload (offline cold start). */
    fun manifestFromCache(rawJson: String): SubscriptionManifest? {
        if (rawJson.isBlank()) return null
        return runCatching { parseManifestJson(rawJson) }.getOrNull()
    }

    /**
     * Unbinds old smartphones from the subscription, keeping this smartphone registered.
     */
    suspend fun resetBoundDevices(
        controlPlaneUrl: String,
        subToken: String,
        keepDeviceId: String,
        keepDeviceName: String
    ): Result<SubscriptionManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = normalizeUrl(controlPlaneUrl).trimEnd('/')
                val tok = java.net.URLEncoder.encode(subToken.trim(), "UTF-8")
                val conn = (URL("$base/api/client/v1/subscription/$tok/devices/reset").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    // Java defaults to Accept: text/html, which makes serveo's free tunnel
                    // serve its warning page instead of proxying to the API.
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "AstraVPN-Android/2.4.0")
                }
                val payload = JSONObject()
                    .put("keep_device_id", keepDeviceId)
                    .put("keep_device_name", keepDeviceName)
                    .toString()
                conn.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(payload) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawJson = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code: $rawJson")
                }
                parseManifestJson(rawJson)
            }
        }

    private fun parseManifestJson(raw: String): SubscriptionManifest {
        val root = JSONObject(raw)
        val nodesArr = root.optJSONArray("nodes")
        val nodes = mutableListOf<VpnNodeItem>()

        if (nodesArr != null) {
            for (i in 0 until nodesArr.length()) {
                val n = nodesArr.getJSONObject(i)
                val tun = n.optJSONObject("tunnel_config")
                nodes.add(
                    VpnNodeItem(
                        id = n.optString("id"),
                        name = n.optString("name"),
                        region = n.optString("region"),
                        countryCode = n.optString("country_code", "NL"),
                        status = n.optString("status", "online"),
                        loadPercent = n.optInt("load_percent", 10),
                        latencyMs = n.optInt("latency_ms", 20),
                        astraUri = n.optString("astra_uri"),
                        udpEndpoint = tun?.optString("server_endpoint", "").orEmpty(),
                        tlsEndpoint = tun?.optString("tls_endpoint", "").orEmpty()
                    )
                )
            }
        }

        val devsArr = root.optJSONArray("devices")
        val devs = mutableListOf<BoundDeviceItem>()
        if (devsArr != null) {
            for (i in 0 until devsArr.length()) {
                val d = devsArr.getJSONObject(i)
                devs.add(
                    BoundDeviceItem(
                        deviceId = d.optString("device_id"),
                        deviceName = d.optString("device_name", "Android"),
                        appVersion = d.optString("app_version")
                    )
                )
            }
        }

        val updObj = root.optJSONObject("app_update")
        val appUpdate = if (updObj != null) {
            AppUpdateMetadata(
                latestVersionCode = updObj.optInt("latest_version_code", APP_VERSION_CODE),
                latestVersionName = updObj.optString("latest_version_name", APP_VERSION_NAME),
                apkDownloadUrl = updObj.optString("apk_download_url"),
                releaseNotes = updObj.optString("release_notes")
            )
        } else null

        return SubscriptionManifest(
            subscriptionToken = root.optString("subscription_token"),
            userName = root.optString("user_name"),
            allowed = root.optBoolean("allowed", true),
            blockReason = root.optString("block_reason"),
            assignedIp = root.optString("assigned_ip"),
            trafficUsedBytes = root.optLong("traffic_used_bytes", 0L),
            trafficLimitBytes = root.optLong("traffic_limit_bytes", 0L),
            trafficResetAt = root.optString("traffic_reset_at", ""),
            planId = root.optString("plan_id", ""),
            planName = root.optString("plan_name", ""),
            planIsTrial = root.optBoolean("plan_is_trial", false),
            maxDevices = root.optInt("max_devices", 3),
            devicesUsed = root.optInt("devices_used", devs.size),
            devices = devs,
            appUpdate = appUpdate,
            recommendedNodeId = root.optString("recommended_node_id"),
            wsEndpoint = root.optString("ws_endpoint", ""),
            nodes = nodes,
            expiresAt = root.optString("expires_at", ""),
            blockReasonRaw = root.optString("block_reason", ""),
            botRenewUrl = root.optString("bot_renew_url", ""),
            supportUrl = root.optString("support_url", ""),
            privacyUrl = root.optString("privacy_url", "")
        )
    }
}
