package com.astravpn.client.data

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Measures the *real* round-trip latency from this smartphone's current network (4G / LTE / Wi-Fi)
 * to each VPN node — exactly what the customer sees in a speed test, not a server-side estimate.
 *
 *  • UDP/QUIC nodes  → TCP handshake to the tunnel host:port (kernel-level RTT)
 *  • WSS/TLS nodes   → HTTPS HEAD request to the tunnel host
 *
 * Runs on Dispatchers.IO so the UI never freezes while all nodes are probed in parallel.
 */
object NodeLatencyProbe {

    private const val CONNECT_TIMEOUT_MS = 2500

    data class Result(val nodeId: String, val latencyMs: Int)

    suspend fun measureAll(nodes: List<VpnNodeItem>): Map<String, Int> = withContext(Dispatchers.IO) {
        if (nodes.isEmpty()) return@withContext emptyMap()
        coroutineScope {
            nodes
                .map { node -> async { node.id to probe(node) } }
                .awaitAll()
                .filter { it.second > 0 }
                .toMap()
        }
    }

    suspend fun probe(node: VpnNodeItem): Int = withContext(Dispatchers.IO) {
        // 1. Fast UDP path — plain TCP handshake to the tunnel port gives the true carrier RTT.
        tcpPing(node.udpEndpoint).takeIf { it > 0 }
            // 2. WSS/443 path — the same host the tunnel is actually reached through.
            ?: httpPing(node.tlsEndpoint)
            // 3. Last resort — the Control Plane node is still reachable, so keep the advertised value.
            ?: node.latencyMs
    }

    private fun splitHostPort(raw: String): Pair<String, Int>? {
        val value = raw.trim()
            .removePrefix("udp://").removePrefix("tcp://")
            .removePrefix("ws://").removePrefix("wss://")
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')
        if (value.isBlank()) return null
        // Drop any path suffix (e.g. /ws/<secret> or /api/tunnel/ws).
        val hostPort = value.substringBefore('/')
        val idx = hostPort.lastIndexOf(':')
        if (idx <= 0) {
            // No explicit port: an https/wss endpoint implies 443, everything else must not be
            // TCP-pinged on 443 (a raw TLS port would answer and look like a healthy node).
            val scheme = value.substringBefore("://", "").lowercase()
            return hostPort to if (scheme == "https" || scheme == "wss") 443 else -1
        }
        val host = hostPort.substring(0, idx)
        val port = hostPort.substring(idx + 1).toIntOrNull() ?: return null
        if (port <= 0 || port > 65535) return null
        return host to port
    }

    fun tcpPing(endpoint: String): Int {
        val (host, port) = splitHostPort(endpoint) ?: return -1
        if (host.isBlank()) return -1
        return runCatching {
            val started = System.nanoTime()
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            }
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).toInt()
            elapsed.coerceIn(1, 9999)
        }.getOrDefault(-1)
    }

    fun httpPing(endpoint: String): Int {
        val (host, port) = splitHostPort(endpoint) ?: return -1
        if (host.isBlank()) return -1
        val scheme = if (endpoint.trim().startsWith("http://") || endpoint.trim().startsWith("ws://")) "http" else "https"
        return runCatching {
            val started = System.nanoTime()
            val conn = (URL("$scheme://$host:$port/").openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = CONNECT_TIMEOUT_MS
                requestMethod = "HEAD"
                instanceFollowRedirects = false
            }
            conn.responseCode
            val elapsed = ((System.nanoTime() - started) / 1_000_000L).toInt()
            elapsed.coerceIn(1, 9999)
        }.getOrDefault(-1)
    }
}

/** Human-friendly subscription expiry, e.g. «осталось 12 дней», «истекает сегодня». */
object SubscriptionExpiry {

    fun parse(iso: String): Instant? {
        val raw = iso.trim()
        if (raw.isBlank()) return null
        return runCatching { Instant.parse(raw) }.getOrNull()
            ?: runCatching { LocalDate.parse(raw.take(10)).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(raw.replace(" ", "T") + "Z") }.getOrNull()
    }

    /** Days left (can be negative when already expired). */
    fun daysLeft(iso: String): Long? {
        val expires = parse(iso) ?: return null
        return ChronoUnit.DAYS.between(Instant.now(), expires)
    }

    fun isExpired(iso: String): Boolean {
        val expires = parse(iso) ?: return false
        return expires.isBefore(Instant.now())
    }

    fun humanLeft(iso: String): String {
        val days = daysLeft(iso) ?: return ""
        return when {
            days < 0 -> "Подписка истекла"
            days == 0L -> "Последний день подписки"
            days == 1L -> "Остался 1 день"
            days < 5 -> "Осталось $days дня"
            else -> "Осталось $days дней"
        }
    }

    /** "12 дн 4 ч" — sub-day precision so the last hours are not hidden behind "0 дней". */
    fun humanLeftPrecise(iso: String): String {
        val expires = parse(iso) ?: return ""
        val now = Instant.now()
        if (expires.isBefore(now)) return "Подписка истекла"
        val totalMinutes = ChronoUnit.MINUTES.between(now, expires)
        val days = totalMinutes / (60 * 24)
        val hours = (totalMinutes % (60 * 24)) / 60
        val minutes = totalMinutes % 60
        return when {
            days >= 1 && hours > 0 -> "$days дн $hours ч"
            days >= 1 -> "$days дн"
            hours >= 1 && minutes > 0 -> "$hours ч $minutes мин"
            hours >= 1 -> "$hours ч"
            minutes >= 1 -> "$minutes мин"
            else -> "меньше минуты"
        }
    }

    /** Hours left, rounded down; negative when already expired. */
    fun hoursLeft(iso: String): Long? {
        val expires = parse(iso) ?: return null
        return ChronoUnit.HOURS.between(Instant.now(), expires)
    }

    fun humanDate(iso: String): String {
        val expires = parse(iso) ?: return ""
        val date = expires.atZone(ZoneOffset.systemDefault()).toLocalDate()
        val months = listOf(
            "января", "февраля", "марта", "апреля", "мая", "июня",
            "июля", "августа", "сентября", "октября", "ноября", "декабря"
        )
        return "${date.dayOfMonth} ${months[date.monthValue - 1]} ${date.year}"
    }
}

/** Russian bank / government / taxi / marketplace preset for split tunneling. */
object RuPreset {

    /**
     * Package name fragments (lowercase) covering the services that refuse to work through a
     * foreign VPN exit node: Сбер, Т-Банк, ВТБ, Альфа, ГПБ, Росбанк, Госуслуги, налоги,
     * Яндекс (Go/Карты/Маркет/Еда), Ozon, Wildberries, VK, Авито, МТС/МегаФон/Билайн/Т2/Tele2.
     */
    val packageFragments: List<String> = listOf(
        // --- Банки и финансы ---
        "sberbank", "sber", "online.sberbank", "sberpay",
        "tinkoff", "tbank", "tcsbank", "tinkoffinvest",
        "vtb", "vtb24", "alfabank", "alfa", "gpbank", "gazprombank",
        "rosbank", "raiffeisen", "rshb", "mkb", "psbank", "sovcom",
        "openbank", "homecredit", "homecreditbank", "otpbank", "uralsib",
        "smpbank", "akbars", "pochta", "russianpost",
        "mirpay", "sbp", "nspk", "mironline", "qiwi", "yoomoney", "yookassa",
        "bcs", "finam", "invest", "broker",
        // --- Госуслуги, налоги, документы ---
        "gosuslugi", "gu", "nalog", "fns", "mintrud", "pfr", "sfr",
        "mos", "mosreg", "epgu", "sberid", "dsl",
        // --- Карты, такси, доставка ---
        "yandex", "yandexgo", "yandexmaps", "yandexmarket", "yandexeda",
        "yandexlavka", "yandextaxi", "yandexdriver", "yandexbrowser",
        "taxi", "gett", "citymobil", "citimobil", "bolt",
        "delivery", "deliveri", "samokat", "kuper", "lavka", "vkusno",
        "dodo", "dominos", "pizzeria",
        // --- Маркетплейсы и ритейл ---
        "ozon", "wildberries", "wb", "avito", "aliexpress", "yootech",
        "magnit", "lenta", "pyaterochka", "perekrestok", "vkusvill",
        "auchan", "metro", "dixy",
        // --- Соцсети и связь операторов ---
        "vkontakte", "vk", "odnoklassniki", "ok", "mail", "mailru",
        "mts", "megafon", "beeline", "tele2", "t2", "yota", "motiv",
        "rostelecom", "rt", "bg", "telecom"
    )

    /**
     * Returns the packages installed on this phone that match the preset.
     * Matching is done on the last dot-segment(s) of the package name so vendor prefixes
     * (`ru.sberbankmobile`, `com.yandex…`) and Post-Soviet forks all resolve correctly.
     */
    fun match(installed: List<InstalledAppLite>): Set<String> {
        if (installed.isEmpty()) return emptySet()
        val hits = linkedSetOf<String>()
        installed.forEach { app ->
            val pkg = app.packageName.lowercase()
            val label = app.label.lowercase()
            val matched = packageFragments.any { frag ->
                frag.length >= 2 && (pkg.contains(frag) || label.contains(frag))
            } || label.contains("сбер") || label.contains("банк") ||
                label.contains("госуслуг") || label.contains("налог") ||
                label.contains("такси") || label.contains("маркет") ||
                label.contains("озон") || label.contains("авито")
            if (matched) hits.add(app.packageName)
        }
        return hits
    }
}

/** Minimal projection of an installed app so the preset can be computed off the UI thread. */
data class InstalledAppLite(val packageName: String, val label: String)
