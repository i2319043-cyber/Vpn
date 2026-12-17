package com.astravpn.client.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import com.astravpn.client.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.time.Instant
import java.util.Locale

/**
 * Small, private, user-exported diagnostic journal. Never upload automatically and never record
 * subscription tokens, GitHub credentials, full Astra URIs, or the random WSS path.
 */
object DiagnosticLog {
    private const val TAG = "AstraVPN-DIAG"
    private const val DIRECTORY = "diagnostics"
    private const val FILE_NAME = "astravpn.log"
    private const val MAX_BYTES = 512 * 1024L
    private val lock = Any()

    private val urlPattern = Regex("(?i)\\b(https?|wss?)://([^/\\s?#]+)(?:/[^\\s?#]*)?(?:\\?[^\\s#]*)?")
    private val bearerPattern = Regex("(?i)\\bBearer\\s+[^\\s,;]+")
    private val subscriptionPattern = Regex("(?i)\\bsub_[A-Za-z0-9_-]{6,}")
    private val githubCodePattern = Regex("\\b[A-Z0-9]{4}-[A-Z0-9]{4}\\b")
    private val githubTokenPattern = Regex("\\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\\b")
    private val secretFieldPattern = Regex("(?i)\\b(access_token|oauth_token|device_code|user_code|subscription_token|sub_token|ws_endpoint|wss_endpoint)\\s*[=:]\\s*[^\\s,;]+")
    private val astraUriPattern = Regex("(?i)\\bastra(?:-sub)?://[^\\s]+")
    private val wsSecretPathPattern = Regex("(?i)(/ws/)[^/?#\\s]+")

    fun record(context: Context, event: String, vararg fields: Pair<String, Any?>) {
        val timestamp = Instant.now().toString()
        val safeEvent = sanitize(event).ifBlank { "event" }
        val safeFields = fields.joinToString(" ") { (key, value) ->
            "${sanitizeKey(key)}=${sanitize(value?.toString().orEmpty())}"
        }
        val line = buildString {
            append(timestamp)
            append(' ')
            append(safeEvent)
            if (safeFields.isNotBlank()) {
                append(' ')
                append(safeFields)
            }
        }.take(900)

        Log.i(TAG, line)
        runCatching {
            synchronized(lock) {
                val file = logFile(context)
                file.parentFile?.mkdirs()
                val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
                if (file.exists() && file.length() + bytes.size > MAX_BYTES) {
                    val oldText = file.readText(Charsets.UTF_8)
                    // Keep a byte-safe margin because error details may contain multi-byte text.
                    val keep = oldText.takeLast((MAX_BYTES / 5).toInt())
                    file.writeText("--- earlier diagnostics truncated ---\n$keep", Charsets.UTF_8)
                }
                FileOutputStream(file, true).use { it.write(bytes) }
            }
        }.onFailure { error ->
            Log.w(TAG, "Could not persist diagnostic event (${error.javaClass.simpleName})")
        }
    }

    /** Returns only a URL hostname; path, query, user-info and fragment are discarded. */
    fun host(value: String): String {
        val raw = value.trim()
        if (raw.isBlank()) return "unknown"
        val withScheme = if (raw.contains("://")) raw else "https://$raw"
        val hostname = runCatching { URI(withScheme).host }.getOrNull().orEmpty()
        return hostname
            .filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }
            .take(253)
            .lowercase(Locale.ROOT)
            .ifBlank { "unknown" }
    }

    /** Shares the local journal only after an explicit user tap. */
    fun share(context: Context) {
        record(context, "diagnostics.share_requested")
        val file = logFile(context)
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText("${Instant.now()} diagnostics.empty\n", Charsets.UTF_8)
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "AstraVPN diagnostic log ${BuildConfig.VERSION_NAME}")
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, "AstraVPN diagnostic log", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Поделиться журналом AstraVPN"))
    }

    // Cache storage keeps the private journal out of Android Auto Backup; sharing is user-triggered.
    private fun logFile(context: Context): File =
        File(File(context.applicationContext.cacheDir, DIRECTORY), FILE_NAME)

    private fun sanitizeKey(value: String): String =
        value.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(48).ifBlank { "field" }

    private fun sanitize(value: String): String {
        var safe = value
        safe = urlPattern.replace(safe) { match ->
            val safeHost = host(match.value)
            "${match.groupValues[1].lowercase(Locale.ROOT)}://$safeHost/<path>"
        }
        safe = bearerPattern.replace(safe, "Bearer <redacted>")
        safe = secretFieldPattern.replace(safe) { "${it.groupValues[1]}=<redacted>" }
        safe = githubTokenPattern.replace(safe, "<github-token-redacted>")
        safe = subscriptionPattern.replace(safe, "sub_<redacted>")
        safe = githubCodePattern.replace(safe, "<github-code-redacted>")
        safe = astraUriPattern.replace(safe, "astra://<redacted>")
        safe = wsSecretPathPattern.replace(safe, "$1<redacted>")
        return safe
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .filter { it.code >= 0x20 && it.code != 0x7f }
            .take(240)
    }
}
