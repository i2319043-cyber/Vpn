package com.astravpn.admin.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.astravpn.admin.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class SavedServerProfile(
    val label: String,
    val url: String,
    val token: String
)

class AdminPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("astravpn_admin_prefs", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", null)
            ?.takeIf { it.isNotBlank() }
            ?: BuildConfig.DEFAULT_CONTROL_PLANE_URL
        set(value) = prefs.edit().putString("server_url", value.trim()).apply()

    var bearerToken: String
        get() = prefs.getString("bearer_token", "") ?: ""
        set(value) = prefs.edit().putString("bearer_token", value.trim()).apply()

    var biometricLockEnabled: Boolean
        get() = prefs.getBoolean("biometric_lock", false)
        set(value) = prefs.edit().putBoolean("biometric_lock", value).apply()

    var pushAlertsEnabled: Boolean
        get() = prefs.getBoolean("push_alerts", true)
        set(value) = prefs.edit().putBoolean("push_alerts", value).apply()

    fun listSavedProfiles(): List<SavedServerProfile> {
        val raw = prefs.getString("saved_profiles_json", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        SavedServerProfile(
                            label = o.optString("label", "VPS"),
                            url = o.optString("url"),
                            token = o.optString("token")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun upsertProfile(label: String, url: String, token: String) {
        val normUrl = url.trim().trimEnd('/')
        val current = listSavedProfiles().toMutableList()
        val idx = current.indexOfFirst { it.url.equals(normUrl, ignoreCase = true) }
        val item = SavedServerProfile(label.ifBlank { normUrl }, normUrl, token)
        if (idx >= 0) current[idx] = item else current.add(0, item)
        val arr = JSONArray()
        current.take(8).forEach {
            arr.put(JSONObject().put("label", it.label).put("url", it.url).put("token", it.token))
        }
        prefs.edit().putString("saved_profiles_json", arr.toString()).apply()
    }
}

data class AdminOverview(
    val serverName: String,
    val publicEndpoint: String,
    val publicTlsEndpoint: String,
    val storageEngine: String,
    val uptimeSeconds: Long,
    val cpuCores: Int,
    val goroutines: Int,
    val ramAllocMb: Double,
    val ramSysMb: Double,
    val activeSessions: Int,
    val totalPeers: Int,
    val enabledPeers: Int,
    val totalNodes: Int,
    val totalOrders: Int,
    val totalRevenueRub: Double,
    val engineRxBytes: Long,
    val engineTxBytes: Long,
    val allTimeRxBytes: Long,
    val allTimeTxBytes: Long
)

data class AdminPeerDevice(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val appVersion: String,
    val lastSeen: String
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
    val expiresAt: String,
    val bytesRx: Long,
    val bytesTx: Long,
    val trafficLimitGb: Double,
    val devicesUsed: Int,
    val maxDevices: Int,
    val devices: List<AdminPeerDevice>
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
    val latencyMs: Int,
    val agentToken: String
)

data class AdminOrderItem(
    val id: String,
    val telegramUserId: Long,
    val telegramUsername: String,
    val planName: String,
    val amount: Double,
    val currency: String,
    val provider: String,
    val status: String
)

data class AdminPromoItem(
    val id: String,
    val code: String,
    val bonusDays: Int,
    val discountPercent: Int,
    val maxUses: Int,
    val usedCount: Int,
    val active: Boolean
)

data class AdminBroadcastItem(
    val id: String,
    val message: String,
    val targetPeerCount: Int,
    val sentCount: Int,
    val status: String
)

data class BillingPricing(
    val monthlyPriceRub: Int,
    val monthlyPriceStars: Int,
    val monthlyPriceUsdt: Double,
    val threeMonthDiscountPercent: Int,
    val annualDiscountPercent: Int
)

data class BillingTariffPreview(
    val id: String,
    val name: String,
    val days: Int,
    val priceRub: Int,
    val priceStars: Int,
    val priceUsdt: Double,
    val isTrial: Boolean
)

data class BillingPricingSnapshot(
    val pricing: BillingPricing,
    val plans: List<BillingTariffPreview>
)

class AdminApiClient {

    fun normalizeBaseUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isEmpty()) return ""
        if (LocalDemoAdminBackend.isDemoUrl(t)) return LocalDemoAdminBackend.DEMO_URL
        return if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
    }

    private fun requestRawText(
        baseUrl: String,
        token: String,
        method: String,
        path: String,
        body: JSONObject? = null
    ): String {
        if (LocalDemoAdminBackend.isDemoUrl(baseUrl)) {
            return LocalDemoAdminBackend.handleRequest(method, path, body)
        }
        val fullUrl = normalizeBaseUrl(baseUrl) + path
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 12000
            setRequestProperty("Content-Type", "application/json")
            // Java defaults to Accept: text/html, which makes serveo's free tunnel show its
            // "Continue to Site" warning page instead of proxying the request to our API.
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "AstraVPN-Android/2.3.0")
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
        if (code !in 200..299) {
            val parsed = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            val errMsg = parsed.optString("error").ifBlank { "HTTP $code" }
            throw IllegalStateException(errMsg)
        }
        return text
    }

    private fun requestJson(
        baseUrl: String,
        token: String,
        method: String,
        path: String,
        body: JSONObject? = null
    ): JSONObject {
        val text = requestRawText(baseUrl, token, method, path, body)
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    private fun parsePeerObject(p: JSONObject): AdminPeerItem {
        val devArr = p.optJSONArray("devices") ?: JSONArray()
        val devList = buildList {
            for (d in 0 until devArr.length()) {
                val dobj = devArr.getJSONObject(d)
                add(
                    AdminPeerDevice(
                        deviceId = dobj.optString("device_id"),
                        deviceName = dobj.optString("device_name", "Android"),
                        platform = dobj.optString("platform", "android"),
                        appVersion = dobj.optString("app_version"),
                        lastSeen = dobj.optString("last_seen")
                    )
                )
            }
        }
        return AdminPeerItem(
            id = p.optString("id"),
            name = p.optString("name"),
            note = p.optString("note"),
            subscriptionToken = p.optString("subscription_token"),
            assignedIp = p.optString("assigned_ip"),
            enabled = p.optBoolean("enabled", true),
            allowed = p.optBoolean("allowed", true),
            blockReason = p.optString("block_reason"),
            online = p.optBoolean("online", false),
            expiresAt = p.optString("expires_at", ""),
            bytesRx = p.optLong("bytes_rx", 0L),
            bytesTx = p.optLong("bytes_tx", 0L),
            trafficLimitGb = p.optDouble("traffic_limit_gb", 0.0),
            devicesUsed = p.optInt("devices_used", devList.size),
            maxDevices = p.optInt("max_devices", 3),
            devices = devList
        )
    }

    suspend fun discoverLiveCloudDemo(): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        if (com.astravpn.admin.BuildConfig.IS_COMMERCIAL) {
            return@withContext Result.failure(
                IllegalStateException("Демо-стенд недоступен в коммерческой версии")
            )
        }
        runCatching {
            val endpointUrl = "https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/live-demo-endpoint.json"
            var cur = endpointUrl
            var redirects = 0
            var conn: HttpURLConnection
            while (true) {
                conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/json")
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
                throw IllegalStateException("Облачный демо-сервер сейчас выключен (код ${conn.responseCode})")
            }
            val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            if (!j.optBoolean("active", true)) {
                val why = j.optString("reason", "").trim()
                throw IllegalStateException(
                    "Облачный демо-сервер сейчас выключен" +
                        if (why.isBlank()) " — попробуйте позже" else " ($why)"
                )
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
            val ordered = candidates.sortedBy { if (it.contains("trycloudflare.com")) 1 else 0 }
            val pass = j.optString("admin_password", "admin")

            val reachable = ordered.firstOrNull { candidate ->
                runCatching {
                    val st = requestJson(candidate, "", "GET", "/api/auth/status")
                    // An interstitial HTML page from the tunnel provider parses as an empty
                    // JSON object, so require the real AstraVPN field to be present.
                    st.optBoolean("authenticated", false) || st.has("password_required")
                }.getOrDefault(false)
            }

            if (reachable.isNullOrBlank()) {
                throw IllegalStateException("Временный облачный демо-сервер сейчас остановлен или недоступен в сети оператора")
            }
            reachable to pass
        }
    }

    suspend fun login(baseUrl: String, password: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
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
                cpuCores = j.optInt("cpu_cores", 1),
                goroutines = j.optInt("goroutines", 10),
                ramAllocMb = j.optDouble("ram_alloc_mb", 12.0),
                ramSysMb = j.optDouble("ram_sys_mb", 32.0),
                activeSessions = j.optInt("active_sessions", 0),
                totalPeers = j.optInt("total_peers", 0),
                enabledPeers = j.optInt("enabled_peers", 0),
                totalNodes = j.optInt("total_nodes", 1),
                totalOrders = j.optInt("total_orders", 0),
                totalRevenueRub = j.optDouble("total_revenue_rub", 0.0),
                engineRxBytes = j.optLong("engine_rx_bytes", 0L),
                engineTxBytes = j.optLong("engine_tx_bytes", 0L),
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
                    add(parsePeerObject(arr.getJSONObject(i)))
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
        maxDevices: Int,
        note: String
    ): Result<AdminPeerItem> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("name", name)
                .put("expires_in_days", days)
                .put("traffic_limit_gb", quotaGb)
                .put("max_devices", maxDevices)
                .put("note", note)
                .put("morphing_enabled", true)
            val res = requestJson(baseUrl, token, "POST", "/api/peers", body)
            parsePeerObject(res.getJSONObject("peer"))
        }
    }

    suspend fun updatePeerCrm(
        baseUrl: String,
        token: String,
        peerId: String,
        extendDays: Int? = null,
        makeUnlimitedExpiry: Boolean = false,
        trafficLimitGb: Double? = null,
        maxDevices: Int? = null,
        note: String? = null,
        resetTraffic: Boolean = false
    ): Result<AdminPeerItem> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            if (extendDays != null && extendDays > 0) body.put("extend_days", extendDays)
            if (makeUnlimitedExpiry) body.put("expires_in_days", 0)
            if (trafficLimitGb != null) body.put("traffic_limit_gb", trafficLimitGb)
            if (maxDevices != null) body.put("max_devices", maxDevices)
            if (note != null) body.put("note", note)
            if (resetTraffic) body.put("reset_traffic", true)
            val res = requestJson(baseUrl, token, "PATCH", "/api/peers/$peerId", body)
            parsePeerObject(res.getJSONObject("peer"))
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

    suspend fun togglePeerEnabled(baseUrl: String, token: String, peerId: String, enabled: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "PATCH", "/api/peers/$peerId", JSONObject().put("enabled", enabled))
                Unit
            }
        }

    suspend fun resetPeerDevices(
        baseUrl: String,
        token: String,
        peerId: String,
        specificDeviceId: String = ""
    ): Result<AdminPeerItem> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("device_id", specificDeviceId)
            val res = requestJson(baseUrl, token, "POST", "/api/peers/$peerId/devices/reset", body)
            parsePeerObject(res.getJSONObject("peer"))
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
                            latencyMs = n.optInt("latency_ms", 20),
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
        endpoint: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("name", name)
                .put("region", name)
                .put("country_code", countryCode.uppercase())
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

    suspend fun fetchOrders(baseUrl: String, token: String): Result<List<AdminOrderItem>> =
        withContext(Dispatchers.IO) {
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
                                telegramUsername = o.optString("telegram_username"),
                                planName = o.optString("plan_name"),
                                amount = o.optDouble("amount", 0.0),
                                currency = o.optString("currency", "RUB"),
                                provider = o.optString("provider", "yookassa"),
                                status = o.optString("status", "pending")
                            )
                        )
                    }
                }
            }
        }

    suspend fun fetchPromos(baseUrl: String, token: String): Result<List<AdminPromoItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val j = requestJson(baseUrl, token, "GET", "/api/promos")
                val arr = j.optJSONArray("promos") ?: JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val pr = arr.getJSONObject(i)
                        add(
                            AdminPromoItem(
                                id = pr.optString("id"),
                                code = pr.optString("code"),
                                bonusDays = pr.optInt("bonus_days", 0),
                                discountPercent = pr.optInt("discount_percent", 0),
                                maxUses = pr.optInt("max_uses", 0),
                                usedCount = pr.optInt("used_count", 0),
                                active = pr.optBoolean("active", true)
                            )
                        )
                    }
                }
            }
        }

    suspend fun createPromo(
        baseUrl: String,
        token: String,
        code: String,
        bonusDays: Int,
        discountPercent: Int,
        maxUses: Int
    ): Result<AdminPromoItem> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("code", code)
                .put("bonus_days", bonusDays)
                .put("discount_percent", discountPercent)
                .put("max_uses", maxUses)
            val res = requestJson(baseUrl, token, "POST", "/api/promos", body)
            val pr = res.getJSONObject("promo")
            AdminPromoItem(
                id = pr.optString("id"),
                code = pr.optString("code"),
                bonusDays = pr.optInt("bonus_days", 0),
                discountPercent = pr.optInt("discount_percent", 0),
                maxUses = pr.optInt("max_uses", 0),
                usedCount = pr.optInt("used_count", 0),
                active = pr.optBoolean("active", true)
            )
        }
    }

    suspend fun deletePromo(baseUrl: String, token: String, promoId: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestJson(baseUrl, token, "DELETE", "/api/promos/$promoId")
                Unit
            }
        }

    suspend fun fetchBroadcasts(baseUrl: String, token: String): Result<List<AdminBroadcastItem>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val j = requestJson(baseUrl, token, "GET", "/api/broadcasts")
                val arr = j.optJSONArray("broadcasts") ?: JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val b = arr.getJSONObject(i)
                        add(
                            AdminBroadcastItem(
                                id = b.optString("id"),
                                message = b.optString("message"),
                                targetPeerCount = b.optInt("target_peer_count", 0),
                                sentCount = b.optInt("sent_count", 0),
                                status = b.optString("status", "pending")
                            )
                        )
                    }
                }
            }
        }

    suspend fun sendBroadcast(baseUrl: String, token: String, message: String): Result<AdminBroadcastItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val res = requestJson(baseUrl, token, "POST", "/api/broadcasts", JSONObject().put("message", message))
                val b = res.getJSONObject("broadcast")
                AdminBroadcastItem(
                    id = b.optString("id"),
                    message = b.optString("message"),
                    targetPeerCount = b.optInt("target_peer_count", 0),
                    sentCount = b.optInt("sent_count", 0),
                    status = b.optString("status", "pending")
                )
            }
        }

    private fun parseBillingPricingSnapshot(root: JSONObject): BillingPricingSnapshot {
        val p = root.getJSONObject("pricing")
        val plans = root.optJSONArray("plans") ?: JSONArray()
        return BillingPricingSnapshot(
            pricing = BillingPricing(
                monthlyPriceRub = p.optInt("monthly_price_rub", 190),
                monthlyPriceStars = p.optInt("monthly_price_stars", 100),
                monthlyPriceUsdt = p.optDouble("monthly_price_usdt", 2.20),
                threeMonthDiscountPercent = p.optInt("three_month_discount_percent", 20),
                annualDiscountPercent = p.optInt("annual_discount_percent", 30)
            ),
            plans = buildList {
                for (i in 0 until plans.length()) {
                    val item = plans.getJSONObject(i)
                    add(
                        BillingTariffPreview(
                            id = item.optString("id"),
                            name = item.optString("name"),
                            days = item.optInt("days"),
                            priceRub = item.optInt("price_rub"),
                            priceStars = item.optInt("price_stars"),
                            priceUsdt = item.optDouble("price_usdt"),
                            isTrial = item.optBoolean("is_trial", false)
                        )
                    )
                }
            }
        )
    }

    suspend fun fetchBillingPricing(baseUrl: String, token: String): Result<BillingPricingSnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                parseBillingPricingSnapshot(requestJson(baseUrl, token, "GET", "/api/billing/pricing"))
            }
        }

    suspend fun updateBillingPricing(
        baseUrl: String,
        token: String,
        pricing: BillingPricing
    ): Result<BillingPricingSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("monthly_price_rub", pricing.monthlyPriceRub)
                .put("monthly_price_stars", pricing.monthlyPriceStars)
                .put("monthly_price_usdt", pricing.monthlyPriceUsdt)
                .put("three_month_discount_percent", pricing.threeMonthDiscountPercent)
                .put("annual_discount_percent", pricing.annualDiscountPercent)
            parseBillingPricingSnapshot(requestJson(baseUrl, token, "PUT", "/api/billing/pricing", body))
        }
    }

    data class ClientLinks(
        val botRenewUrl: String,
        val supportUrl: String,
        val privacyUrl: String
    )

    suspend fun fetchClientLinks(baseUrl: String, token: String): Result<ClientLinks> = withContext(Dispatchers.IO) {
        runCatching {
            val j = requestJson(baseUrl, token, "GET", "/api/settings")
            ClientLinks(
                botRenewUrl = j.optString("bot_renew_url", ""),
                supportUrl = j.optString("support_url", ""),
                privacyUrl = j.optString("privacy_url", "")
            )
        }
    }

    suspend fun updateClientLinks(
        baseUrl: String,
        token: String,
        botRenewUrl: String,
        supportUrl: String,
        privacyUrl: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("bot_renew_url", botRenewUrl.trim())
                .put("support_url", supportUrl.trim())
                .put("privacy_url", privacyUrl.trim())
            requestJson(baseUrl, token, "PUT", "/api/settings", body)
            Unit
        }
    }

    suspend fun exportBackupJson(baseUrl: String, token: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                requestRawText(baseUrl, token, "GET", "/api/backup/export")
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
                val r = res.getJSONObject("report")
                "OK (${transport.uppercase()}) • Handshake ${r.optDouble("handshake_ms")} мс • RTT ${r.optDouble("roundtrip_ms")} мс"
            }
        }
}
