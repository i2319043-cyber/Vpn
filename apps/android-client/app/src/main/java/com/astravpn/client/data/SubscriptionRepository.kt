package com.astravpn.client.data

import android.content.Context
import android.os.Build
import com.astravpn.client.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobilecore.Mobilecore
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class LiveDemoEndpoint(
    val controlPlaneUrl: String,
    val subscriptionToken: String,
    val wssUpgradeVerified: Boolean,
    /** Safe diagnostic only; the manifest's secret WebSocket path is never included. */
    val wssDiagnostic: String = ""
)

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

class SubscriptionRepository(private val context: Context) {

    companion object {
        // Built from BuildConfig, NOT typed by hand: a hard-coded code here drifts from
        // versionCode in build.gradle.kts and the app starts treating ITSELF as outdated —
        // which is exactly how "update to the version you already have" appeared in the UI.
        @JvmField
        val APP_VERSION_CODE: Int = BuildConfig.VERSION_CODE

        @JvmField
        val APP_VERSION_NAME: String = BuildConfig.VERSION_NAME

        // Match the Go mobile client's WebSocket handshake: HTTP/1.1 is required for the
        // RFC 6455 Upgrade, and discovery must use the same ALPN rather than accidentally
        // negotiating HTTP/2 and rejecting a route that the VPN client can use.
        private const val WSS_ALPN_PROTOCOL = "http/1.1"
        // Match the Go mobile client's 10-second WebSocket handshake rung.
        private const val WSS_UPGRADE_PROBE_TIMEOUT_MS = 10_000
    }

    private data class CandidateCheck(
        val controlPlaneUrl: String,
        val wssUpgradeVerified: Boolean,
        val wssDiagnostic: String = ""
    )

    private class WssProbeException(val safeReason: String) : Exception(safeReason)

    suspend fun discoverLiveCloudDemo(): Result<LiveDemoEndpoint> = withContext(Dispatchers.IO) {
        DiagnosticLog.record(context, "demo.discovery.started", "source" to "github_release_asset")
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
            DiagnosticLog.record(
                context,
                "demo.discovery.asset_http_result",
                "http_status" to conn.responseCode,
                "redirects" to redirects
            )
            if (conn.responseCode != 200) {
                throw IllegalStateException("Облачный демо-сервер сейчас перезапускается (HTTP ${conn.responseCode})")
            }
            val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            if (!j.optBoolean("active", true)) {
                DiagnosticLog.record(context, "demo.discovery.asset_inactive")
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
            // Prefer non-Cloudflare tunnels (lhr.life / pinggy.link / serveousercontent) over trycloudflare.com on RU mobile LTE.
            val ordered = candidates.sortedBy { if (it.contains("trycloudflare.com")) 1 else 0 }
            val subTok = j.optString("demo_sub_token")
            DiagnosticLog.record(
                context,
                "demo.discovery.candidates_loaded",
                "candidate_count" to ordered.size,
                "subscription_token_present" to subTok.isNotBlank()
            )
            if (subTok.isBlank()) {
                throw IllegalStateException("Данные облачного демо-сервера не полные")
            }

            // An HTTPS API check alone can select a mirror that answers WebSocket requests with
            // an ordinary HTTP 200 page. Probe the exact ws_endpoint from that mirror's manifest
            // on this phone's current network, and prefer a mirror that completes RFC 6455's 101
            // upgrade. Keep the first HTTPS-only mirror as a diagnostic result; do not mistake a
            // WSS edge failure for an inactive server and dispatch another GitHub workflow.
            var firstHttpReachable: CandidateCheck? = null
            var verified: CandidateCheck? = null
            for ((candidateIndex, candidate) in ordered.withIndex()) {
                val candidateHost = mirrorHostForDiagnostic(candidate)
                DiagnosticLog.record(
                    context,
                    "demo.discovery.candidate_started",
                    "candidate" to (candidateIndex + 1),
                    "host" to candidateHost
                )
                val apiProbe = runCatching { isAstraApiReachable(candidate) }
                apiProbe.exceptionOrNull()?.let { error ->
                    DiagnosticLog.record(
                        context,
                        "demo.discovery.api_probe_failed",
                        "candidate" to (candidateIndex + 1),
                        "host" to candidateHost,
                        "error_type" to error.javaClass.simpleName
                    )
                }
                val apiReachable = apiProbe.getOrDefault(false)
                DiagnosticLog.record(
                    context,
                    "demo.discovery.api_probe_result",
                    "candidate" to (candidateIndex + 1),
                    "host" to candidateHost,
                    "reachable" to apiReachable
                )
                if (!apiReachable) continue
                val check = try {
                    val secretEndpoint = fetchDiscoveryWssEndpoint(candidate, subTok)
                    val secretFailure = runCatching {
                        probeWebSocketUpgrade(secretEndpoint, route = "manifest")
                    }.exceptionOrNull()
                    if (secretFailure == null) {
                        CandidateCheck(candidate, wssUpgradeVerified = true)
                    } else {
                        // Older clients and some public edges still support the legacy route.
                        // It is tried only after the per-install hidden path failed.
                        val legacyEndpoint = secretEndpoint.resolve("/api/tunnel/ws")
                        val legacyFailure = runCatching {
                            probeWebSocketUpgrade(legacyEndpoint, route = "legacy")
                        }.exceptionOrNull()
                        if (legacyFailure == null) {
                            CandidateCheck(candidate, wssUpgradeVerified = true)
                        } else {
                            val mirrorHost = mirrorHostForDiagnostic(candidate)
                            CandidateCheck(
                                candidate,
                                wssUpgradeVerified = false,
                                wssDiagnostic = "mirror $mirrorHost; manifest route: ${summarizeWssFailure(secretFailure)}; " +
                                    "legacy /api/tunnel/ws route: ${summarizeWssFailure(legacyFailure)}"
                            )
                        }
                    }
                } catch (error: Exception) {
                    CandidateCheck(
                        candidate,
                        wssUpgradeVerified = false,
                        wssDiagnostic = "mirror ${mirrorHostForDiagnostic(candidate)}; manifest route: ${summarizeWssFailure(error)}"
                    )
                }
                DiagnosticLog.record(
                    context,
                    "demo.discovery.candidate_result",
                    "host" to candidateHost,
                    "wss_verified" to check.wssUpgradeVerified,
                    "wss_diagnostic" to check.wssDiagnostic
                )
                if (firstHttpReachable == null) firstHttpReachable = check
                if (check.wssUpgradeVerified) {
                    verified = check
                    break
                }
            }

            val selected = verified ?: firstHttpReachable
                ?: throw IllegalStateException("Временный облачный демо-сервер сейчас недоступен в сети оператора")
            LiveDemoEndpoint(
                controlPlaneUrl = selected.controlPlaneUrl,
                subscriptionToken = subTok,
                wssUpgradeVerified = selected.wssUpgradeVerified,
                wssDiagnostic = selected.wssDiagnostic
            )
        }.onSuccess { endpoint ->
            DiagnosticLog.record(
                context,
                "demo.discovery.completed",
                "host" to DiagnosticLog.host(endpoint.controlPlaneUrl),
                "wss_verified" to endpoint.wssUpgradeVerified
            )
        }.onFailure { error ->
            DiagnosticLog.record(
                context,
                "demo.discovery.failed",
                "error_type" to error.javaClass.simpleName,
                "error_message" to error.message
            )
        }
    }

    private fun isAstraApiReachable(candidate: String): Boolean {
        val host = DiagnosticLog.host(candidate)
        DiagnosticLog.record(context, "demo.discovery.api_probe_started", "host" to host)
        val probe = (URL("${candidate.trimEnd('/')}/api/auth/status").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "application/json")
            connectTimeout = 4500
            readTimeout = 4500
        }
        return try {
            val status = probe.responseCode
            if (status != 200) {
                DiagnosticLog.record(context, "demo.discovery.api_probe_http_result", "host" to host, "http_status" to status)
                return false
            }
            val body = probe.inputStream.bufferedReader().use { it.readText() }
            // Tunnel providers may answer 200 with an HTML interstitial page, so require
            // the actual AstraVPN JSON response before treating a mirror as reachable.
            val validApiResponse = body.trimStart().startsWith("{") && JSONObject(body).has("authenticated")
            DiagnosticLog.record(
                context,
                "demo.discovery.api_probe_http_result",
                "host" to host,
                "http_status" to status,
                "valid_api_json" to validApiResponse
            )
            validApiResponse
        } finally {
            probe.disconnect()
        }
    }

    private fun fetchDiscoveryWssEndpoint(candidate: String, subToken: String): URI {
        val host = DiagnosticLog.host(candidate)
        DiagnosticLog.record(context, "demo.discovery.manifest_request_started", "host" to host)
        val encodedToken = java.net.URLEncoder.encode(subToken.trim(), "UTF-8")
        val appVersion = java.net.URLEncoder.encode(APP_VERSION_NAME, "UTF-8")
        val endpoint = URL(
            "${candidate.trimEnd('/')}/api/client/v1/subscription/$encodedToken?app_version=$appVersion"
        )
        val conn = (endpoint.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
            connectTimeout = 4500
            readTimeout = 4500
        }
        val raw = try {
            val status = conn.responseCode
            DiagnosticLog.record(
                context,
                "demo.discovery.manifest_http_result",
                "host" to host,
                "http_status" to status
            )
            if (status !in 200..299) {
                throw WssProbeException("subscription manifest HTTP $status")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val root = JSONObject(raw)
        if (!root.optBoolean("allowed", true)) {
            DiagnosticLog.record(context, "demo.discovery.manifest_rejected", "host" to host)
            throw WssProbeException("subscription is not allowed")
        }
        val advertised = root.optString("ws_endpoint").trim().takeIf { it.isNotBlank() }
            ?: advertisedNodeWssEndpoint(root)
            ?: throw WssProbeException("subscription did not advertise a WSS endpoint")
        val validated = validateDemoWssEndpoint(candidate, advertised)
        DiagnosticLog.record(
            context,
            "demo.discovery.wss_endpoint_validated",
            "host" to (validated.host ?: "unknown"),
            "path_present" to !validated.rawPath.isNullOrBlank()
        )
        return validated
    }

    private fun advertisedNodeWssEndpoint(manifest: JSONObject): String? {
        val nodes = manifest.optJSONArray("nodes") ?: return null
        val recommendedId = manifest.optString("recommended_node_id")
        var fallback = ""
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val endpoint = node.optJSONObject("tunnel_config")?.optString("tls_endpoint").orEmpty().trim()
            if (endpoint.isBlank()) continue
            if (node.optString("id") == recommendedId) return endpoint
            if (fallback.isBlank()) fallback = endpoint
        }
        return fallback.takeIf { it.isNotBlank() }
    }

    private fun validateDemoWssEndpoint(candidate: String, advertised: String): URI {
        val mirror = runCatching { URI(candidate) }.getOrElse {
            throw WssProbeException("invalid mirror URL")
        }
        val endpoint = runCatching { URI(advertised) }.getOrElse {
            throw WssProbeException("invalid advertised WSS URL")
        }
        if (!mirror.scheme.equals("https", ignoreCase = true) || mirror.host.isNullOrBlank()) {
            throw WssProbeException("mirror is not HTTPS")
        }
        if (!endpoint.scheme.equals("wss", ignoreCase = true) || endpoint.host.isNullOrBlank()) {
            throw WssProbeException("manifest WSS endpoint is invalid")
        }
        if (!endpoint.host.equals(mirror.host, ignoreCase = true)) {
            throw WssProbeException("manifest WSS host does not match mirror")
        }
        if (endpoint.port != -1 && endpoint.port != 443) {
            throw WssProbeException("manifest WSS endpoint is not on HTTPS port 443")
        }
        if (endpoint.userInfo != null || endpoint.fragment != null || endpoint.rawPath.isNullOrBlank() || endpoint.rawPath == "/") {
            throw WssProbeException("manifest WSS path is invalid")
        }
        return endpoint
    }

    private fun mirrorHostForDiagnostic(candidate: String): String {
        val host = runCatching { URI(candidate).host }.getOrNull().orEmpty()
        val safe = host.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }.take(253)
        return safe.ifBlank { "unknown" }
    }

    private fun isPinggyFreeHost(host: String): Boolean {
        val normalized = host.trimEnd('.').lowercase(Locale.ROOT)
        return normalized == "pinggy-free.link" || normalized.endsWith(".pinggy-free.link") ||
            normalized == "free.pinggy.net" || normalized.endsWith(".free.pinggy.net")
    }

    /** Reads only non-sensitive response headers; the request's random WSS path is never logged. */
    private fun responseHeaderDiagnostics(reader: BufferedReader, socket: SSLSocket): String {
        val previousTimeout = socket.soTimeout
        val diagnostics = mutableMapOf<String, String>()
        try {
            // Keep a slow/malformed edge from turning an HTTP response into a long preflight stall.
            socket.soTimeout = minOf(previousTimeout, 1_200)
            var lines = 0
            while (lines++ < 32) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                if (name !in setOf("server", "content-type")) continue
                val value = line.substring(colon + 1).trim()
                    .filter { it.code in 0x20..0x7e }
                    .take(120)
                if (value.isNotBlank()) diagnostics[name] = value
            }
        } catch (_: Exception) {
            // The HTTP status remains useful even if the edge stalls while sending headers.
        } finally {
            runCatching { socket.soTimeout = previousTimeout }
        }
        val details = listOf("server", "content-type").mapNotNull { name ->
            diagnostics[name]?.let { "$name=$it" }
        }
        return if (details.isEmpty()) "" else " (${details.joinToString(", ")})"
    }

    /** Performs a verified, browser-shaped HTTP/1.1 WebSocket upgrade without sending VPN data. */
    private fun probeWebSocketUpgrade(endpoint: URI, route: String) {
        val host = endpoint.host ?: throw WssProbeException("WSS host is missing")
        val port = endpoint.port.takeIf { it > 0 } ?: 443
        val tcp = Socket()
        var tls: SSLSocket? = null
        var stage = "tcp_connect"
        DiagnosticLog.record(context, "demo.discovery.wss_probe_started", "host" to host, "route" to route)
        try {
            tcp.connect(InetSocketAddress(host, port), WSS_UPGRADE_PROBE_TIMEOUT_MS)
            DiagnosticLog.record(context, "demo.discovery.wss_tcp_connected", "host" to host, "port" to port, "route" to route)
            stage = "tls_handshake"
            val tlsSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(tcp, host, port, true) as SSLSocket
            tls = tlsSocket
            tlsSocket.soTimeout = WSS_UPGRADE_PROBE_TIMEOUT_MS
            val sslParameters = tlsSocket.sslParameters
            sslParameters.endpointIdentificationAlgorithm = "HTTPS"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // The VPN engine explicitly offers HTTP/1.1 in its TLS ClientHello before
                // sending the Upgrade request. Keep protocol negotiation identical so the edge
                // handles both preflight and the real VPN handshake as HTTP/1.1 WebSockets.
                sslParameters.applicationProtocols = arrayOf(WSS_ALPN_PROTOCOL)
            }
            tlsSocket.sslParameters = sslParameters
            tlsSocket.startHandshake()
            DiagnosticLog.record(context, "demo.discovery.wss_tls_connected", "host" to host, "route" to route)

            stage = "http_upgrade"
            val keyBytes = ByteArray(16)
            SecureRandom().nextBytes(keyBytes)
            val key = Base64.getEncoder().encodeToString(keyBytes)
            val requestTarget = endpoint.rawPath.ifBlank { "/" } + endpoint.rawQuery?.let { "?$it" }.orEmpty()
            val authority = endpoint.rawAuthority ?: host
            val request = buildString {
                append("GET $requestTarget HTTP/1.1\r\n")
                append("Host: $authority\r\n")
                if (isPinggyFreeHost(host)) append("X-Pinggy-No-Splash: true\r\n")
                append("Connection: Upgrade\r\n")
                append("Pragma: no-cache\r\n")
                append("Cache-Control: no-cache\r\n")
                append("User-Agent: Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36\r\n")
                append("Upgrade: websocket\r\n")
                append("Origin: https://$authority\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Accept-Encoding: gzip, deflate, br\r\n")
                append("Accept-Language: ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7\r\n")
                append("Sec-WebSocket-Key: $key\r\n")
                append("Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n")
                append("\r\n")
            }
            tlsSocket.outputStream.write(request.toByteArray(Charsets.US_ASCII))
            tlsSocket.outputStream.flush()

            val reader = BufferedReader(InputStreamReader(tlsSocket.inputStream, Charsets.US_ASCII))
            val statusLine = reader.readLine() ?: throw WssProbeException("WSS Upgrade returned an empty response")
            val statusCode = Regex("^HTTP/1\\.[01]\\s+(\\d{3})(?:\\s.*)?$")
                .matchEntire(statusLine)?.groupValues?.getOrNull(1)
                ?: throw WssProbeException("WSS Upgrade returned an invalid HTTP status")
            DiagnosticLog.record(
                context,
                "demo.discovery.wss_http_result",
                "host" to host,
                "route" to route,
                "http_status" to statusCode.toIntOrNull()
            )
            if (statusCode != "101") {
                val responseDetails = responseHeaderDiagnostics(reader, tlsSocket)
                throw WssProbeException("WSS Upgrade returned HTTP $statusCode$responseDetails")
            }

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: throw WssProbeException("WSS Upgrade headers ended early")
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
            val expectedAccept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            )
            val connectionTokens = headers["connection"].orEmpty().split(',').map { it.trim() }
            if (!headers["upgrade"].equals("websocket", ignoreCase = true) ||
                connectionTokens.none { it.equals("upgrade", ignoreCase = true) } ||
                headers["sec-websocket-accept"] != expectedAccept
            ) {
                throw WssProbeException("WSS server returned an incomplete WebSocket upgrade")
            }
            DiagnosticLog.record(
                context,
                "demo.discovery.wss_probe_verified",
                "host" to host,
                "route" to route,
                "http_status" to 101
            )
        } catch (error: Exception) {
            DiagnosticLog.record(
                context,
                "demo.discovery.wss_probe_failed",
                "host" to host,
                "route" to route,
                "stage" to stage,
                "error_type" to error.javaClass.simpleName,
                "reason" to summarizeWssFailure(error)
            )
            throw error
        } finally {
            runCatching { tls?.close() }
            if (tls == null) runCatching { tcp.close() }
        }
    }

    private fun summarizeWssFailure(error: Throwable): String = when (error) {
        is WssProbeException -> error.safeReason
        is SocketTimeoutException -> "WSS Upgrade timed out"
        is UnknownHostException -> "WSS DNS lookup failed"
        is SSLException -> "WSS TLS validation failed"
        else -> "WSS endpoint is unavailable"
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
                DiagnosticLog.record(
                    context,
                    "subscription.manifest.request_started",
                    "host" to DiagnosticLog.host(base),
                    "token_present" to subToken.isNotBlank(),
                    "device_id_present" to deviceId.isNotBlank()
                )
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
                DiagnosticLog.record(
                    context,
                    "subscription.manifest.http_result",
                    "host" to DiagnosticLog.host(base),
                    "http_status" to code
                )
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val rawJson = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val errMsg = runCatching { JSONObject(rawJson).optString("error") }.getOrDefault("")
                        .ifBlank { "HTTP $code: $rawJson" }
                    throw IllegalStateException(errMsg)
                }
                lastRawManifestJson = rawJson
                val manifest = parseManifestJson(rawJson)
                DiagnosticLog.record(
                    context,
                    "subscription.manifest.loaded",
                    "node_count" to manifest.nodes.size,
                    "allowed" to manifest.allowed
                )
                manifest
            }.onFailure { error ->
                DiagnosticLog.record(
                    context,
                    "subscription.manifest.failed",
                    "host" to DiagnosticLog.host(controlPlaneUrl),
                    "error_type" to error.javaClass.simpleName
                )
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
