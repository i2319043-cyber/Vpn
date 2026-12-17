package com.astravpn.client.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class GitHubClientIdRejected : Exception("GitHub не принял Client ID. Проверьте Client ID и Device Flow.")

/** OAuth device flow: no GitHub secret is included in the APK. */
class GithubDemoLauncher(context: Context) {
    private val appContext = context.applicationContext
    private val plain = context.getSharedPreferences("github_lab_config", Context.MODE_PRIVATE)
    private val encrypted by lazy {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(context, "github_lab_auth", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }
    var clientId: String
        get() = plain.getString("client_id", "").orEmpty()
        set(value) {
            val clean = value.trim()
            if (clean != clientId) {
                encrypted.edit().remove("token").apply()
                DiagnosticLog.record(appContext, "github.client_id.changed", "cached_token_cleared" to true)
            }
            plain.edit().putString("client_id", clean).apply()
        }

    private fun form(values: Map<String, String>) = values.entries.joinToString("&") {
        "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
    }

    private fun request(url: String, method: String, body: String, token: String? = null): Pair<Int, String> {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 15000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (token != null) {
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("Content-Type", "application/json")
            } else setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            doOutput = true
        }
        return try {
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally { c.disconnect() }
    }

    suspend fun token(onCode: suspend (String, String) -> Unit): String {
        val cachedToken = try {
            encrypted.getString("token", null)
        } catch (error: Exception) {
            DiagnosticLog.record(
                appContext,
                "github.token.cache_read_failed",
                "error_type" to error.javaClass.simpleName
            )
            throw error
        }
        if (!cachedToken.isNullOrBlank()) {
            DiagnosticLog.record(appContext, "github.token.reused", "source" to "encrypted_preferences")
            return cachedToken
        }
        DiagnosticLog.record(appContext, "github.token.cache_miss")
        if (clientId.isBlank()) {
            DiagnosticLog.record(appContext, "github.device_flow.blocked", "reason" to "client_id_missing")
            throw IllegalStateException("Сначала укажите Client ID приложения GitHub")
        }

        DiagnosticLog.record(appContext, "github.device_code.request_started", "host" to "github.com")
        val device = withContext(Dispatchers.IO) {
            val (status, body) = try {
                request("https://github.com/login/device/code", "POST",
                    form(mapOf("client_id" to clientId, "scope" to "public_repo")))
            } catch (error: IOException) {
                DiagnosticLog.record(
                    appContext,
                    "github.device_code.request_failed",
                    "error_type" to error.javaClass.simpleName
                )
                throw IllegalStateException("Не удалось запросить код GitHub: ошибка сети (${error.javaClass.simpleName})", error)
            }
            DiagnosticLog.record(appContext, "github.device_code.http_result", "http_status" to status)
            if (status == 404) {
                DiagnosticLog.record(appContext, "github.device_code.rejected", "reason" to "client_id_or_device_flow")
                throw GitHubClientIdRejected()
            }
            if (status != 200) throw IllegalStateException("Не удалось начать авторизацию GitHub (HTTP $status)")
            JSONObject(body)
        }
        val code = device.optString("device_code")
        val userCode = device.optString("user_code")
        val uri = device.optString("verification_uri")
        if (code.isBlank() || userCode.isBlank() || uri != "https://github.com/login/device") {
            DiagnosticLog.record(
                appContext,
                "github.device_code.response_invalid",
                "device_code_present" to code.isNotBlank(),
                "user_code_present" to userCode.isNotBlank(),
                "verification_uri_valid" to (uri == "https://github.com/login/device")
            )
            throw IllegalStateException("GitHub не вернул данные авторизации; проверьте Device Flow")
        }
        val expiresInSec = device.optLong("expires_in", 900)
        var interval = device.optLong("interval", 5).coerceAtLeast(5)
        DiagnosticLog.record(
            appContext,
            "github.device_code.received",
            "user_code_displayed" to true,
            "poll_interval_sec" to interval,
            "expires_in_sec" to expiresInSec
        )
        onCode(userCode, uri)
        val deadline = android.os.SystemClock.elapsedRealtime() + expiresInSec * 1000
        var pollCount = 0
        try {
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                delay(interval * 1000)
                pollCount++
                val result = try {
                    withContext(Dispatchers.IO) {
                        val (status, body) = request("https://github.com/login/oauth/access_token", "POST",
                            form(mapOf("client_id" to clientId, "device_code" to code,
                                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")))
                        if (status != 200) {
                            DiagnosticLog.record(
                                appContext,
                                "github.token_poll.http_error",
                                "poll" to pollCount,
                                "http_status" to status
                            )
                            throw IllegalStateException("Ошибка авторизации GitHub (HTTP $status)")
                        }
                        DiagnosticLog.record(
                            appContext,
                            "github.token_poll.http_result",
                            "poll" to pollCount,
                            "http_status" to status
                        )
                        JSONObject(body)
                    }
                } catch (error: IOException) {
                    // A transient network timeout should not discard a still-valid device code.
                    // Keep polling at the server-specified interval until its expiry.
                    DiagnosticLog.record(
                        appContext,
                        "github.token_poll.network_error",
                        "poll" to pollCount,
                        "error_type" to error.javaClass.simpleName
                    )
                    continue
                }
                val access = result.optString("access_token")
                if (access.isNotBlank()) {
                    // Do not dispatch a workflow until the reusable credential is durably saved.
                    val saved = withContext(Dispatchers.IO) {
                        encrypted.edit().putString("token", access).commit()
                    }
                    DiagnosticLog.record(
                        appContext,
                        "github.token_poll.completed",
                        "poll" to pollCount,
                        "access_token_received" to true
                    )
                    DiagnosticLog.record(appContext, "github.token.persist_result", "saved" to saved)
                    if (!saved) throw IllegalStateException("Не удалось сохранить авторизацию GitHub на устройстве")
                    return access
                }
                val oauthError = result.optString("error")
                val safeError = when (oauthError) {
                    "authorization_pending", "slow_down", "access_denied", "expired_token" -> oauthError
                    else -> "other"
                }
                DiagnosticLog.record(
                    appContext,
                    "github.token_poll.result",
                    "poll" to pollCount,
                    "oauth_error" to safeError,
                    "poll_interval_sec" to interval
                )
                when (oauthError) {
                    "authorization_pending" -> Unit
                    "slow_down" -> interval += 5
                    "access_denied" -> throw IllegalStateException("Доступ к GitHub отклонён")
                    "expired_token" -> throw IllegalStateException("Код GitHub истёк. Повторите запуск")
                    else -> throw IllegalStateException("GitHub не подтвердил авторизацию")
                }
            }
        } catch (cancelled: CancellationException) {
            DiagnosticLog.record(appContext, "github.device_flow.cancelled", "poll_count" to pollCount)
            throw cancelled
        }
        DiagnosticLog.record(appContext, "github.device_flow.expired", "poll_count" to pollCount)
        throw IllegalStateException("Не удалось получить подтверждение GitHub до истечения кода. Проверьте связь и повторите вход")
    }

    suspend fun dispatch(token: String) = withContext(Dispatchers.IO) {
        DiagnosticLog.record(
            appContext,
            "github.workflow.dispatch_started",
            "workflow" to "live-demo.yml",
            "ref" to "main"
        )
        val (status, _) = try {
            request("https://api.github.com/repos/i2319043-cyber/Vpn/actions/workflows/live-demo.yml/dispatches",
                "POST", "{\"ref\":\"main\"}", token)
        } catch (error: IOException) {
            DiagnosticLog.record(
                appContext,
                "github.workflow.dispatch_network_error",
                "error_type" to error.javaClass.simpleName
            )
            throw IllegalStateException("Нет ответа GitHub при запуске сервера (${error.javaClass.simpleName}). Запуск мог быть принят; проверьте Actions перед повтором.", error)
        }
        DiagnosticLog.record(appContext, "github.workflow.dispatch_http_result", "http_status" to status)
        if (status == 401) {
            val removed = encrypted.edit().remove("token").commit()
            DiagnosticLog.record(appContext, "github.token.invalidated", "http_status" to status, "removed" to removed)
            throw IllegalStateException("GitHub отклонил сохранённую авторизацию (HTTP 401). Повторный код нужен из-за отозванного или недействительного токена.")
        }
        if (status != 204) {
            DiagnosticLog.record(appContext, "github.workflow.dispatch_rejected", "http_status" to status)
            throw IllegalStateException("GitHub не запустил сервер (HTTP $status). Проверьте права GitHub и доступность workflow")
        }
        DiagnosticLog.record(appContext, "github.workflow.dispatch_accepted", "http_status" to status)
    }
}
