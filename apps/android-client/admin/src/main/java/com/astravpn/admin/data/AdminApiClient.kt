package com.astravpn.admin.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class AdminPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("astravpn_admin_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "") ?: ""
        set(value) = prefs.edit().putString("server_url", value.trim()).apply()

    var bearerToken: String
        get() = prefs.getString("bearer_token", "") ?: ""
        set(value) = prefs.edit().putString("bearer_token", value.trim()).apply()
}

data class AdminOverview(
    val serverName: String,
    val publicEndpoint: String,
    val publicTlsEndpoint: String,
    val storageEngine: String,
    val uptimeSeconds: Long,
    val activeSessions: Int,
    val totalPeers: Int,
    val enabledPeers: Int,
    val totalNodes: Int,
    val totalOrders: Int,
    val totalRevenueRub: Double,
    val allTimeRxBytes: Long,
    val allTimeTxBytes: Long
)

data class AdminPeerItem(
    val id: String,
    val name: String,
    val note: String,
    val subscriptionToken: String,
    val assignedIp: String,
    val enabled: Boolean,
    val allowed: Boolean,
    val blockReason: String,
    val online: Boolean,
    val bytesRx: Long,
    val bytesTx: Long,
    val trafficLimitGb: Double,
    val devicesUsed: Int,
    val maxDevices: Int
)

data class AdminPeerConfigExport(
    val subscriptionToken: String,
    val subscriptionUrl: String,
    val astraUri: String,
    val qrBitmap: Bitmap?
)

data class AdminNodeItem(
    val id: String,
    val name: String,
    val region: String,
    val countryCode: String,
    val endpoint: String,
    val status: String,
    val isLocal: Boolean,
    val activeSessions: Int,
    val loadPercent: Int,
    val agentToken: String
)

data class AdminOrderItem(
    val id: String,
    val telegramUserId: Long,
    val planName: String,
    val amount: Double,
    val currency: String,
    val provider: String,
    val status: String
)

class AdminApiClient {

    fun normalizeBaseUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return ""
        return if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
    }

    private fun requestJson(
        baseUrl: String,
        token: String,
        method: String,
        path: String,
        body: JSONObject? = null
    ): JSONObject {
        val fullUrl = normalizeBaseUrl(baseUrl) + path
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Content-Type", "application/json")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (body != null) {
                doOutput = true
            }
        }
        if (body != null) {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { w ->
                w.write(body.toString())
            }
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        val parsed = runCatching { JSONObject(text) }.getOrElse { JSONObject() }

        if (code !in 200..299) {
            val errMsg = parsed.optString("error").ifBlank { "HTTP $code" }
            throw IllegalStateException(errMsg)
        }
        return parsed
    }

    suspend fun login(baseUrl: String, password: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            // Check if server is running in --no-auth mode first
            val st = requestJson(baseUrl, "", "GET", "/api/auth/status")
            if (st.optBoolean("auth_disabled", false)) {
                return@runCatching "no-auth"
            }
            val res = requestJson(
                baseUrl,
                "",
                "POST",
                "/api/auth/login",
                JSONObject().put("password", password)
            )
            res.optString("token").ifBlank { throw IllegalStateException("Пустой токен авторизации") }
        }
    }

    suspend fun fetchOverview(baseUrl: String, token: String): Result<AdminOverview> = withContext(Dispatchers.IO) {
        runCatching {
            val j = requestJson(baseUrl, token, "GET", "/api/overview")
            AdminOverview(
                serverName = j.optString("server_name", "AstraVPN Primary"),
                publicEndpoint = j.optString("public_endpoint", "-"),
                publicTlsEndpoint = j.optString("public_tls_endpoint", ""),
                storageEngine = j.optString("storage_engine", "SQLite WAL"),
                uptimeSeconds = j.optLong("uptime_seconds", 0L),
                activeSessions = j.optInt("active_sessions", 0),
                totalPeers = j.optInt("total_peers", 0),
                enabledPeers = j.optInt("enabled_peers", 0),
                totalNodes = j.optInt("total_nodes", 1),
                totalOrders = j.optInt("total_orders", 0),
                totalRevenueRub = j.optDouble("total_revenue_rub", 0.0),
                allTimeRxBytes = j.optLong("all_time_rx_bytes", 0L),
                allTimeTxBytes = j.optLong("all_time_tx_bytes", 0L)
            )
        }
    }

    suspend fun fetchPeers(baseUrl: String, token: String): Result<List<AdminPeerItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val j = requestJson(baseUrl, token, "GET", "/api/peers")
            val arr = j.optJSONArray("peers") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    add(
                        AdminPeerItem(
                            id = p.optString("id"),
                            name = p.optString("name"),
                            note = p.optString("note"),
                            subscriptionToken = p.optString("subscription_token"),
                            assignedIp = p.optString("assigned_ip"),
                            enabled = p.optBoolean("enabled", true),
                            allowed = p.optBoolean("allowed", true),
                            blockReason = p.optString("block_reason"),
                            online = p.optBoolean("online", false),
                            bytesRx = p.optLong("bytes_rx", 0L),
                            bytesTx = p.optLong("bytes_tx", 0L),
                            trafficLimitGb = p.optDouble("traffic_limit_gb", 0.0),
                            devicesUsed = p.optInt("devices_used", 0),
                            maxDevices = p.optInt("max_devices", 3)
                        )
                    )
                }
            }
        }
    }

    suspend fun createPeer(
        baseUrl: String,
        token: String,
        name: String,
        days: Int,
        quotaGb: Double,
        note: String
    ): Result<AdminPeerItem> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("name", name)
                .put("expires_in_days", days)
                .put("traffic_limit_gb", quotaGb)
                .put("note", note)
                .put("morphing_enabled", true)
            val res = requestJson(baseUrl, token, "POST", "/api/peers", body)
            val p = res.getJSONObject("peer")
            AdminPeerItem(
                id = p.optString("id"),
                name = p.optString("name"),
                note = p.optString("note"),
                subscriptionToken = p.optString("subscription_token"),
                assignedIp = p.optString("assigned_ip"),
                enabled = p.optBoolean("enabled", true),
                allowed = p.optBoolean("allowed", true),
                blockReason = p.optString("block_reason"),
                online = false,
                bytesRx = 0L,
                bytesTx = 0L,
                trafficLimitGb = quotaGb,
                devicesUsed = 0,
                maxDevices = p.optInt("max_devices", 3)
            )
        }
    }

    suspend fun exportPeerConfig(baseUrl: String, token: String, peerId: String): Result<AdminPeerConfigExport> =
        withContext(Dispatchers.IO) {
            runCatching {
                val res = requestJson(baseUrl, token, "GET", "/api/peers/$peerId/config")
                val dataUrl = res.optString("qr_data_url")
                val bmp = if (dataUrl.startsWith("data:image/png;base64,")) {
                    val raw = Base64.decode(dataUrl.removePrefix("data:image/png;base64,"), Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(raw, 0, raw.size)
                } else null
                AdminPeerConfigExport(
                    subscriptionToken = res.optString("subscription_token"),
                    subscriptionUrl = res.optString("subscription_url"),
                    astraUri = res.optString("astra_uri"),
                    qrBitmap = bmp
                )
            }
        }

    suspend fun togglePeer(baseUrl: String, token: String, peerId: String, enabled: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "PATCH", "/api/peers/$peerId", JSONObject().put("enabled", enabled))
                Unit
            }
        }

    suspend fun resetPeerDevices(baseUrl: String, token: String, peerId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "POST", "/api/peers/$peerId/devices/reset", JSONObject())
                Unit
            }
        }

    suspend fun deletePeer(baseUrl: String, token: String, peerId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "DELETE", "/api/peers/$peerId")
                Unit
            }
        }

    suspend fun fetchNodes(baseUrl: String, token: String): Result<List<AdminNodeItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val j = requestJson(baseUrl, token, "GET", "/api/nodes")
            val arr = j.optJSONArray("nodes") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val n = arr.getJSONObject(i)
                    add(
                        AdminNodeItem(
                            id = n.optString("id"),
                            name = n.optString("name"),
                            region = n.optString("region"),
                            countryCode = n.optString("country_code", "NL"),
                            endpoint = n.optString("endpoint"),
                            status = n.optString("status", "standby"),
                            isLocal = n.optBoolean("is_local", false),
                            activeSessions = n.optInt("active_sessions", 0),
                            loadPercent = n.optInt("load_percent", 0),
                            agentToken = n.optString("agent_token")
                        )
                    )
                }
            }
        }
    }

    suspend fun createNode(
        baseUrl: String,
        token: String,
        name: String,
        countryCode: String,
        region: String,
        endpoint: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("name", name)
                .put("country_code", countryCode)
                .put("region", region)
                .put("endpoint", endpoint)
            val res = requestJson(baseUrl, token, "POST", "/api/nodes", body)
            res.optString("deploy_command")
        }
    }

    suspend fun deleteNode(baseUrl: String, token: String, nodeId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "DELETE", "/api/nodes/$nodeId")
                Unit
            }
        }

    suspend fun fetchOrders(baseUrl: String, token: String): Result<List<AdminOrderItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val j = requestJson(baseUrl, token, "GET", "/api/orders")
            val arr = j.optJSONArray("orders") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        AdminOrderItem(
                            id = o.optString("id"),
                            telegramUserId = o.optLong("telegram_user_id", 0L),
                            planName = o.optString("plan_name"),
                            amount = o.optDouble("amount", 0.0),
                            currency = o.optString("currency", "RUB"),
                            provider = o.optString("provider"),
                            status = o.optString("status")
                        )
                    )
                }
            }
        }
    }

    suspend fun runSelfTest(baseUrl: String, token: String, transport: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val res = requestJson(
                    baseUrl,
                    token,
                    "POST",
                    "/api/diagnostics/selftest",
                    JSONObject().put("transport", transport)
                )
                val rep = res.getJSONObject("report")
                val ok = rep.optBoolean("overall_success", false)
                val hs = String.format("%.2f", rep.optDouble("handshake_ms", 0.0))
                val rtt = String.format("%.2f", rep.optDouble("average_rtt_ms", 0.0))
                val rx = rep.optInt("packets_received", 0)
                val tx = rep.optInt("packets_sent", 0)
                if (ok) {
                    "✅ Туннель ${transport.uppercase()} исправен · Handshake $hs ms · RTT $rtt ms · Пакеты $rx/$tx"
                } else {
                    "❌ Ошибка самотеста (${transport.uppercase()}): пакеты $rx/$tx"
                }
            }
        }
}
