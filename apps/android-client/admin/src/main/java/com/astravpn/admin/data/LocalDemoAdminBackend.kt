package com.astravpn.admin.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

/**
 * Interactive local sandbox simulator embedded inside AstraVPN-Admin.apk (`demo://cluster`),
 * allowing the owner to explore and test 100% of CRM, QR generation, Device unbinding,
 * Live Speed Graphs, Multi-Node Cluster, Promo codes, Broadcasts, and Backup Export offline
 * before renting their own production VPS.
 */
object LocalDemoAdminBackend {

    const val DEMO_URL = "demo://cluster"

    private val startedAtMs = System.currentTimeMillis() - 18_420_000L
    private var simRxBytes = 48_920_000_000L
    private var simTxBytes = 14_310_000_000L
    private var nextOctet = 5

    private data class MutablePeer(
        val id: String,
        var name: String,
        var note: String,
        val subToken: String,
        val assignedIp: String,
        var enabled: Boolean,
        var online: Boolean,
        var expiresAtMs: Long?, // null = eternal
        var bytesRx: Long,
        var bytesTx: Long,
        var trafficLimitGb: Double,
        var maxDevices: Int,
        val devices: MutableList<AdminPeerDevice>
    )

    private val peers = mutableListOf(
        MutablePeer(
            id = "peer_demo_1",
            name = "@alex_pro",
            note = "VIP Годовой • Оплата СБП",
            subToken = "sub_DemoAlexPro99",
            assignedIp = "10.8.0.2",
            enabled = true,
            online = true,
            expiresAtMs = System.currentTimeMillis() + 312L * 86_400_000L,
            bytesRx = 28_400_000_000L,
            bytesTx = 6_120_000_000L,
            trafficLimitGb = 0.0,
            maxDevices = 3,
            devices = mutableListOf(
                AdminPeerDevice("dev_s24u91a2", "Samsung Galaxy S24 Ultra", "android", "2.2.0", "2026-12-01"),
                AdminPeerDevice("dev_tab981bc", "Xiaomi Pad 6 Pro", "android", "2.2.0", "2026-12-01")
            )
        ),
        MutablePeer(
            id = "peer_demo_2",
            name = "@marina_design",
            note = "Звёзды Telegram • 1 мес",
            subToken = "sub_DemoMarina77",
            assignedIp = "10.8.0.3",
            enabled = true,
            online = true,
            expiresAtMs = System.currentTimeMillis() + 24L * 86_400_000L,
            bytesRx = 14_850_000_000L,
            bytesTx = 3_900_000_000L,
            trafficLimitGb = 100.0,
            maxDevices = 3,
            devices = mutableListOf(
                AdminPeerDevice("dev_px8pro11", "Google Pixel 8 Pro", "android", "2.2.0", "2026-12-01"),
                AdminPeerDevice("dev_smg54a02", "Samsung A54", "android", "2.2.0", "2026-11-30"),
                AdminPeerDevice("dev_poco6x88", "POCO X6 Pro", "android", "2.2.0", "2026-11-29")
            )
        ),
        MutablePeer(
            id = "peer_demo_3",
            name = "@dmitry_test",
            note = "Пробный период 3 дня",
            subToken = "sub_DemoTrial03",
            assignedIp = "10.8.0.4",
            enabled = false,
            online = false,
            expiresAtMs = System.currentTimeMillis() - 86_400_000L,
            bytesRx = 5_670_000_000L,
            bytesTx = 910_000_000L,
            trafficLimitGb = 10.0,
            maxDevices = 2,
            devices = mutableListOf(
                AdminPeerDevice("dev_redmi13", "Redmi Note 13", "android", "2.2.0", "2026-11-28")
            )
        )
    )

    private val nodes = mutableListOf(
        AdminNodeItem(
            id = "node_local",
            name = "Sweden #1 (Stockholm)",
            region = "Stockholm, SE",
            countryCode = "SE",
            endpoint = "185.212.44.10:51820",
            status = "online",
            isLocal = true,
            activeSessions = 2,
            loadPercent = 18,
            latencyMs = 21,
            agentToken = "agt_primary"
        ),
        AdminNodeItem(
            id = "node_nl_1",
            name = "Netherlands #1 (Amsterdam)",
            region = "Amsterdam, NL",
            countryCode = "NL",
            endpoint = "94.142.241.77:51820",
            status = "online",
            isLocal = false,
            activeSessions = 5,
            loadPercent = 34,
            latencyMs = 29,
            agentToken = "agt_nl_demo"
        ),
        AdminNodeItem(
            id = "node_de_1",
            name = "Germany #1 (Frankfurt)",
            region = "Frankfurt, DE",
            countryCode = "DE",
            endpoint = "45.132.19.88:51820",
            status = "online",
            isLocal = false,
            activeSessions = 3,
            loadPercent = 24,
            latencyMs = 26,
            agentToken = "agt_de_demo"
        )
    )

    private val orders = mutableListOf(
        AdminOrderItem("ord_901", 41892011L, "alex_pro", "Astra Max — 1 год (-40%)", 1790.0, "RUB", "yookassa", "paid"),
        AdminOrderItem("ord_902", 77281940L, "marina_design", "Astra Pro — 1 месяц", 130.0, "XTR", "tg_stars", "paid"),
        AdminOrderItem("ord_903", 55910234L, "crypto_whale", "Astra Pro — 3 месяца", 6.9, "USDT", "cryptobot", "paid")
    )

    private val promos = mutableListOf(
        AdminPromoItem("prm_1", "START7", 7, 0, 100, 14, true),
        AdminPromoItem("prm_2", "VIP30", 30, 0, 25, 4, true)
    )

    private val broadcasts = mutableListOf(
        AdminBroadcastItem(
            "bc_demo1",
            "🚀 Запустили новую скоростную локацию Germany #1 (Frankfurt) с поддержкой YouTube 4K!",
            42,
            42,
            "sent"
        )
    )

    private var pricingMonthlyRub = 190
    private var pricingMonthlyStars = 100
    private var pricingMonthlyUsdt = 2.20
    private var pricingThreeMonthDiscount = 20
    private var pricingAnnualDiscount = 30

    private fun demoBillingPricingResponse(): JSONObject {
        fun discountedWhole(base: Int, months: Int, discountPercent: Int): Int =
            kotlin.math.round(base.toDouble() * months * (100 - discountPercent) / 100.0).toInt()
        fun discountedUsdt(base: Double, months: Int, discountPercent: Int): Double =
            kotlin.math.round(base * months * (100 - discountPercent) / 100.0 * 100.0) / 100.0

        val plans = JSONArray()
            .put(JSONObject().put("id", "trial_3d").put("name", "Бесплатный тест (3 дня)").put("days", 3).put("is_trial", true))
            .put(JSONObject().put("id", "pro_30d").put("name", "Astra Pro — 1 месяц").put("days", 30)
                .put("price_rub", pricingMonthlyRub).put("price_stars", pricingMonthlyStars).put("price_usdt", pricingMonthlyUsdt))
            .put(JSONObject().put("id", "pro_90d").put("name", "Astra Pro — 3 месяца (-${pricingThreeMonthDiscount}%)").put("days", 90)
                .put("price_rub", discountedWhole(pricingMonthlyRub, 3, pricingThreeMonthDiscount))
                .put("price_stars", discountedWhole(pricingMonthlyStars, 3, pricingThreeMonthDiscount))
                .put("price_usdt", discountedUsdt(pricingMonthlyUsdt, 3, pricingThreeMonthDiscount)))
            .put(JSONObject().put("id", "pro_365d").put("name", "Astra Max — 1 год (-${pricingAnnualDiscount}%)").put("days", 365)
                .put("price_rub", discountedWhole(pricingMonthlyRub, 12, pricingAnnualDiscount))
                .put("price_stars", discountedWhole(pricingMonthlyStars, 12, pricingAnnualDiscount))
                .put("price_usdt", discountedUsdt(pricingMonthlyUsdt, 12, pricingAnnualDiscount)))
        return JSONObject()
            .put("pricing", JSONObject()
                .put("monthly_price_rub", pricingMonthlyRub)
                .put("monthly_price_stars", pricingMonthlyStars)
                .put("monthly_price_usdt", pricingMonthlyUsdt)
                .put("three_month_discount_percent", pricingThreeMonthDiscount)
                .put("annual_discount_percent", pricingAnnualDiscount))
            .put("plans", plans)
    }

    fun isDemoUrl(url: String): Boolean = url.trim().startsWith("demo://", ignoreCase = true)

    @Synchronized
    fun handleRequest(method: String, path: String, body: JSONObject?): String {
        // Advance realistic traffic throughput on each poll so the live Mbps graph animates!
        val rxStep = Random.nextLong(2_400_000L, 9_800_000L) // ~6..26 Mbps
        val txStep = Random.nextLong(800_000L, 3_600_000L)   // ~2..9 Mbps
        simRxBytes += rxStep
        simTxBytes += txStep
        peers.firstOrNull { it.online }?.let {
            it.bytesRx += rxStep
            it.bytesTx += txStep
        }

        return when {
            path == "/api/auth/status" -> JSONObject()
                .put("authenticated", true)
                .put("auth_disabled", true)
                .toString()

            path == "/api/billing/pricing" && method == "GET" -> demoBillingPricingResponse().toString()

            path == "/api/billing/pricing" && method == "PUT" -> {
                val b = body ?: JSONObject()
                pricingMonthlyRub = b.optInt("monthly_price_rub", pricingMonthlyRub)
                pricingMonthlyStars = b.optInt("monthly_price_stars", pricingMonthlyStars)
                pricingMonthlyUsdt = b.optDouble("monthly_price_usdt", pricingMonthlyUsdt)
                pricingThreeMonthDiscount = b.optInt("three_month_discount_percent", pricingThreeMonthDiscount)
                pricingAnnualDiscount = b.optInt("annual_discount_percent", pricingAnnualDiscount)
                demoBillingPricingResponse().toString()
            }

            path == "/api/settings" -> JSONObject()
                .put("server_name", "AstraVPN Lab · офлайн-стенд")
                .put("public_endpoint", "10.8.0.1:51820")
                .put("public_tls_endpoint", "wss://demo.lab/api/tunnel/ws")
                .put("dns_servers", JSONArray().put("1.1.1.1").put("8.8.8.8"))
                .put("mtu", 1360)
                .put("obfuscation", true)
                .put("bot_renew_url", "https://t.me/AstraVPN_bot")
                .put("support_url", "https://t.me/AstraVPN_support")
                .put("privacy_url", "https://example.com/astravpn/privacy")
                .toString()

            path == "/api/overview" -> {
                val uptimeSec = (System.currentTimeMillis() - startedAtMs) / 1000L
                val totalRx = peers.sumOf { it.bytesRx }
                val totalTx = peers.sumOf { it.bytesTx }
                JSONObject()
                    .put("server_name", "AstraVPN Demo Cluster")
                    .put("public_endpoint", "185.212.44.10:51820")
                    .put("public_tls_endpoint", "185.212.44.10:443")
                    .put("storage_engine", "SQLite WAL (Demo)")
                    .put("uptime_seconds", uptimeSec)
                    .put("cpu_cores", 4)
                    .put("goroutines", 38 + Random.nextInt(0, 6))
                    .put("ram_alloc_mb", 18.4)
                    .put("ram_sys_mb", 64.0)
                    .put("active_sessions", peers.count { it.online })
                    .put("total_peers", peers.size)
                    .put("enabled_peers", peers.count { it.enabled })
                    .put("total_nodes", nodes.size)
                    .put("total_orders", orders.size)
                    .put("total_revenue_rub", 2692.5)
                    .put("engine_rx_bytes", simRxBytes)
                    .put("engine_tx_bytes", simTxBytes)
                    .put("all_time_rx_bytes", totalRx)
                    .put("all_time_tx_bytes", totalTx)
                    .toString()
            }

            path == "/api/peers" && method == "GET" -> {
                val arr = JSONArray()
                peers.forEach { arr.put(peerToJson(it)) }
                JSONObject().put("peers", arr).toString()
            }

            path == "/api/peers" && method == "POST" -> {
                val b = body ?: JSONObject()
                val days = b.optInt("expires_in_days", 30)
                val expMs = if (days > 0) System.currentTimeMillis() + days * 86_400_000L else null
                val id = "peer_demo_${System.currentTimeMillis() % 100000}"
                val tok = "sub_" + abs(id.hashCode()).toString(16) + "DemoKey"
                val created = MutablePeer(
                    id = id,
                    name = b.optString("name", "Новый клиент"),
                    note = b.optString("note", ""),
                    subToken = tok,
                    assignedIp = "10.8.0.${nextOctet++}",
                    enabled = true,
                    online = false,
                    expiresAtMs = expMs,
                    bytesRx = 0L,
                    bytesTx = 0L,
                    trafficLimitGb = b.optDouble("traffic_limit_gb", 0.0),
                    maxDevices = b.optInt("max_devices", 3),
                    devices = mutableListOf()
                )
                peers.add(0, created)
                JSONObject().put("peer", peerToJson(created)).toString()
            }

            path.startsWith("/api/peers/") && path.endsWith("/config") -> {
                val id = path.removePrefix("/api/peers/").removeSuffix("/config")
                val p = peers.find { it.id == id } ?: peers.first()
                val qrB64 = generateStylizedQrDataUrl(p.subToken)
                // Build a genuine base64url astra:// URI so it can even be imported into AstraVPN Client!
                val cfgJson = JSONObject()
                    .put("version", 1)
                    .put("profile_name", p.name)
                    .put("node_id", "node_local")
                    .put("node_name", "Sweden #1 (Demo)")
                    .put("country_code", "SE")
                    .put("server_endpoint", "185.212.44.10:51820")
                    .put("tls_endpoint", "185.212.44.10:443")
                    .put("server_public_key", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                    .put("peer_short_id", "a1b2c3d4e5f60718")
                    .put("client_private_key", "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
                    .put("preshared_key", "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff")
                    .put("assigned_ip", p.assignedIp)
                    .put("subnet_prefix", 24)
                    .put("dns", JSONArray().put("1.1.1.1").put("8.8.8.8"))
                    .put("mtu", 1380)
                    .put("morphing", true)
                    .toString()
                val encoded = Base64.encodeToString(
                    cfgJson.toByteArray(Charsets.UTF_8),
                    Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
                )
                val uri = "astra://$encoded#${p.name.replace(" ", "_")}"
                JSONObject()
                    .put("subscription_token", p.subToken)
                    .put("subscription_url", uri)
                    .put("astra_uri", uri)
                    .put("qr_data_url", qrB64)
                    .toString()
            }

            path.startsWith("/api/peers/") && path.endsWith("/devices/reset") -> {
                val id = path.removePrefix("/api/peers/").removeSuffix("/devices/reset")
                val p = peers.find { it.id == id } ?: throw IllegalStateException("Клиент не найден")
                val devId = body?.optString("device_id", "").orEmpty()
                if (devId.isBlank()) {
                    p.devices.clear()
                } else {
                    p.devices.removeAll { it.deviceId == devId }
                }
                JSONObject().put("peer", peerToJson(p)).toString()
            }

            path.startsWith("/api/peers/") && method == "PATCH" -> {
                val id = path.removePrefix("/api/peers/")
                val p = peers.find { it.id == id } ?: throw IllegalStateException("Клиент не найден")
                val b = body ?: JSONObject()
                if (b.has("enabled")) p.enabled = b.optBoolean("enabled")
                if (b.has("traffic_limit_gb")) p.trafficLimitGb = b.optDouble("traffic_limit_gb")
                if (b.has("max_devices")) p.maxDevices = b.optInt("max_devices", 3)
                if (b.has("note")) p.note = b.optString("note")
                if (b.optBoolean("reset_traffic", false)) {
                    p.bytesRx = 0L
                    p.bytesTx = 0L
                }
                if (b.has("expires_in_days") && b.optInt("expires_in_days") <= 0) {
                    p.expiresAtMs = null
                }
                if (b.has("extend_days")) {
                    val addDays = b.optInt("extend_days", 0)
                    val base = p.expiresAtMs?.takeIf { it > System.currentTimeMillis() } ?: System.currentTimeMillis()
                    p.expiresAtMs = base + addDays * 86_400_000L
                    p.enabled = true
                }
                JSONObject().put("peer", peerToJson(p)).toString()
            }

            path.startsWith("/api/peers/") && method == "DELETE" -> {
                val id = path.removePrefix("/api/peers/")
                peers.removeAll { it.id == id }
                JSONObject().put("ok", true).toString()
            }

            path == "/api/nodes" && method == "GET" -> {
                val arr = JSONArray()
                nodes.forEach { n ->
                    arr.put(
                        JSONObject()
                            .put("id", n.id)
                            .put("name", n.name)
                            .put("region", n.region)
                            .put("country_code", n.countryCode)
                            .put("endpoint", n.endpoint)
                            .put("status", n.status)
                            .put("is_local", n.isLocal)
                            .put("active_sessions", n.activeSessions)
                            .put("load_percent", n.loadPercent)
                            .put("latency_ms", n.latencyMs)
                            .put("agent_token", n.agentToken)
                    )
                }
                JSONObject().put("nodes", arr).toString()
            }

            path == "/api/nodes" && method == "POST" -> {
                val b = body ?: JSONObject()
                val n = AdminNodeItem(
                    id = "node_${System.currentTimeMillis() % 10000}",
                    name = b.optString("name", "Finland #1"),
                    region = b.optString("region", "Helsinki"),
                    countryCode = b.optString("country_code", "FI"),
                    endpoint = b.optString("endpoint", "95.216.10.20:51820"),
                    status = "standby",
                    isLocal = false,
                    activeSessions = 0,
                    loadPercent = 5,
                    latencyMs = 24,
                    agentToken = "agt_${abs(System.nanoTime() % 999999)}"
                )
                nodes.add(n)
                JSONObject()
                    .put("deploy_command", "sudo ./bin/vpn-node --control-url 'https://your-vps:8080' --agent-token '${n.agentToken}' --public-endpoint '${n.endpoint}'")
                    .toString()
            }

            path.startsWith("/api/nodes/") && method == "DELETE" -> {
                val id = path.removePrefix("/api/nodes/")
                nodes.removeAll { it.id == id && !it.isLocal }
                JSONObject().put("ok", true).toString()
            }

            path == "/api/orders" -> {
                val arr = JSONArray()
                orders.forEach { o ->
                    arr.put(
                        JSONObject()
                            .put("id", o.id)
                            .put("telegram_user_id", o.telegramUserId)
                            .put("telegram_username", o.telegramUsername)
                            .put("plan_name", o.planName)
                            .put("amount", o.amount)
                            .put("currency", o.currency)
                            .put("provider", o.provider)
                            .put("status", o.status)
                    )
                }
                JSONObject().put("orders", arr).toString()
            }

            path == "/api/promos" && method == "GET" -> {
                val arr = JSONArray()
                promos.forEach { pr ->
                    arr.put(
                        JSONObject()
                            .put("id", pr.id)
                            .put("code", pr.code)
                            .put("bonus_days", pr.bonusDays)
                            .put("discount_percent", pr.discountPercent)
                            .put("max_uses", pr.maxUses)
                            .put("used_count", pr.usedCount)
                            .put("active", pr.active)
                    )
                }
                JSONObject().put("promos", arr).toString()
            }

            path == "/api/promos" && method == "POST" -> {
                val b = body ?: JSONObject()
                val code = b.optString("code").trim().uppercase()
                if (code.isEmpty()) throw IllegalStateException("Укажите код промокода")
                val item = AdminPromoItem(
                    id = "prm_${System.currentTimeMillis() % 10000}",
                    code = code,
                    bonusDays = b.optInt("bonus_days", 7),
                    discountPercent = b.optInt("discount_percent", 0),
                    maxUses = b.optInt("max_uses", 100),
                    usedCount = 0,
                    active = true
                )
                promos.add(0, item)
                JSONObject().put(
                    "promo",
                    JSONObject()
                        .put("id", item.id)
                        .put("code", item.code)
                        .put("bonus_days", item.bonusDays)
                        .put("discount_percent", item.discountPercent)
                        .put("max_uses", item.maxUses)
                        .put("used_count", 0)
                        .put("active", true)
                ).toString()
            }

            path.startsWith("/api/promos/") && method == "DELETE" -> {
                val id = path.removePrefix("/api/promos/")
                promos.removeAll { it.id == id }
                JSONObject().put("ok", true).toString()
            }

            path == "/api/broadcasts" && method == "GET" -> {
                val arr = JSONArray()
                broadcasts.forEach { bc ->
                    arr.put(
                        JSONObject()
                            .put("id", bc.id)
                            .put("message", bc.message)
                            .put("target_peer_count", bc.targetPeerCount)
                            .put("sent_count", bc.sentCount)
                            .put("status", bc.status)
                    )
                }
                JSONObject().put("broadcasts", arr).toString()
            }

            path == "/api/broadcasts" && method == "POST" -> {
                val msg = body?.optString("message").orEmpty().trim()
                if (msg.isEmpty()) throw IllegalStateException("Введите текст рассылки")
                val bc = AdminBroadcastItem(
                    id = "bc_${System.currentTimeMillis() % 10000}",
                    message = msg,
                    targetPeerCount = peers.size,
                    sentCount = peers.size,
                    status = "sent"
                )
                broadcasts.add(0, bc)
                JSONObject().put(
                    "broadcast",
                    JSONObject()
                        .put("id", bc.id)
                        .put("message", bc.message)
                        .put("target_peer_count", bc.targetPeerCount)
                        .put("sent_count", bc.sentCount)
                        .put("status", bc.status)
                ).toString()
            }

            path == "/api/backup/export" -> {
                val peersArr = JSONArray()
                peers.forEach { peersArr.put(peerToJson(it)) }
                JSONObject()
                    .put("backup_version", 2)
                    .put("mode", "demo_cluster_snapshot")
                    .put("exported_at", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
                    .put("peers", peersArr)
                    .toString(2)
            }

            path == "/api/diagnostics/selftest" -> {
                JSONObject()
                    .put(
                        "report",
                        JSONObject()
                            .put("handshake_ms", 4.2)
                            .put("roundtrip_ms", 1.8)
                    )
                    .toString()
            }

            else -> JSONObject().toString()
        }
    }

    private fun peerToJson(p: MutablePeer): JSONObject {
        val now = System.currentTimeMillis()
        val expired = p.expiresAtMs != null && now > p.expiresAtMs!!
        val overQuota = p.trafficLimitGb > 0 && (p.bytesRx + p.bytesTx) >= (p.trafficLimitGb * 1024 * 1024 * 1024).toLong()
        val allowed = p.enabled && !expired && !overQuota
        val expStr = p.expiresAtMs?.let {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date(it))
        } ?: ""

        val devArr = JSONArray()
        p.devices.forEach { d ->
            devArr.put(
                JSONObject()
                    .put("device_id", d.deviceId)
                    .put("device_name", d.deviceName)
                    .put("platform", d.platform)
                    .put("app_version", d.appVersion)
                    .put("last_seen", d.lastSeen)
            )
        }

        return JSONObject()
            .put("id", p.id)
            .put("name", p.name)
            .put("note", p.note)
            .put("subscription_token", p.subToken)
            .put("assigned_ip", p.assignedIp)
            .put("enabled", p.enabled)
            .put("allowed", allowed)
            .put("block_reason", if (!allowed) "expired_or_disabled" else "")
            .put("online", p.online && allowed)
            .put("expires_at", expStr)
            .put("bytes_rx", p.bytesRx)
            .put("bytes_tx", p.bytesTx)
            .put("traffic_limit_gb", p.trafficLimitGb)
            .put("devices_used", p.devices.size)
            .put("max_devices", p.maxDevices)
            .put("devices", devArr)
    }

    private fun generateStylizedQrDataUrl(seedText: String): String {
        val size = 300
        val modules = 25
        val cell = size / modules
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }

        fun drawFinder(mx: Int, my: Int) {
            for (dy in 0..6) {
                for (dx in 0..6) {
                    val border = dx == 0 || dx == 6 || dy == 0 || dy == 6
                    val inner = dx in 2..4 && dy in 2..4
                    if (border || inner) {
                        canvas.drawRect(
                            ((mx + dx) * cell).toFloat(),
                            ((my + dy) * cell).toFloat(),
                            ((mx + dx + 1) * cell).toFloat(),
                            ((my + dy + 1) * cell).toFloat(),
                            paint
                        )
                    }
                }
            }
        }

        drawFinder(1, 1)
        drawFinder(modules - 8, 1)
        drawFinder(1, modules - 8)

        var hash = seedText.hashCode()
        for (y in 1 until modules - 1) {
            for (x in 1 until modules - 1) {
                val inTopLeft = x <= 8 && y <= 8
                val inTopRight = x >= modules - 9 && y <= 8
                val inBottomLeft = x <= 8 && y >= modules - 9
                if (inTopLeft || inTopRight || inBottomLeft) continue
                hash = hash * 1664525 + 1013904223
                if ((hash ushr 16) % 2 == 0) {
                    canvas.drawRect(
                        (x * cell).toFloat(),
                        (y * cell).toFloat(),
                        ((x + 1) * cell).toFloat(),
                        ((y + 1) * cell).toFloat(),
                        paint
                    )
                }
            }
        }

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
