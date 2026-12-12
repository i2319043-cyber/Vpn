package com.astravpn.client.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
            if (clean != clientId) encrypted.edit().remove("token").apply()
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
        encrypted.getString("token", null)?.let { return it }
        if (clientId.isBlank()) throw IllegalStateException("Сначала укажите Client ID приложения GitHub")
        val device = withContext(Dispatchers.IO) {
            val (status, body) = try {
                request("https://github.com/login/device/code", "POST",
                    form(mapOf("client_id" to clientId, "scope" to "public_repo")))
            } catch (e: IOException) {
                throw IllegalStateException("Не удалось запросить код GitHub: ошибка сети (${e.javaClass.simpleName})", e)
            }
            if (status == 404) throw GitHubClientIdRejected()
            if (status != 200) throw IllegalStateException("Не удалось начать авторизацию GitHub (HTTP $status)")
            JSONObject(body)
        }
        val code = device.optString("device_code")
        val userCode = device.optString("user_code")
        val uri = device.optString("verification_uri")
        if (code.isBlank() || userCode.isBlank() || uri != "https://github.com/login/device")
            throw IllegalStateException("GitHub не вернул данные авторизации; проверьте Device Flow")
        onCode(userCode, uri)
        var interval = device.optLong("interval", 5).coerceAtLeast(5)
        val deadline = android.os.SystemClock.elapsedRealtime() + device.optLong("expires_in", 900) * 1000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(interval * 1000)
            val result = try {
                withContext(Dispatchers.IO) {
                    val (status, body) = request("https://github.com/login/oauth/access_token", "POST",
                        form(mapOf("client_id" to clientId, "device_code" to code,
                            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")))
                    if (status != 200) throw IllegalStateException("Ошибка авторизации GitHub (HTTP $status)")
                    JSONObject(body)
                }
            } catch (e: IOException) {
                // A transient network timeout should not discard a still-valid device code.
                // Keep polling at the server-specified interval until its expiry.
                continue
            }
            val access = result.optString("access_token")
            if (access.isNotBlank()) {
                // Do not dispatch a workflow until the reusable credential is durably saved.
                // apply() updates memory immediately but can be lost if Android kills the app
                // right after the first Device Flow completes.
                val saved = withContext(Dispatchers.IO) {
                    encrypted.edit().putString("token", access).commit()
                }
                if (!saved) throw IllegalStateException("Не удалось сохранить авторизацию GitHub на устройстве")
                return access
            }
            when (result.optString("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5
                "access_denied" -> throw IllegalStateException("Доступ к GitHub отклонён")
                "expired_token" -> throw IllegalStateException("Код GitHub истёк. Повторите запуск")
                else -> throw IllegalStateException("GitHub не подтвердил авторизацию")
            }
        }
        throw IllegalStateException("Не удалось получить подтверждение GitHub до истечения кода. Проверьте связь и повторите вход")
    }

    suspend fun dispatch(token: String) = withContext(Dispatchers.IO) {
        val (status, _) = try {
            request("https://api.github.com/repos/i2319043-cyber/Vpn/actions/workflows/live-demo.yml/dispatches",
                "POST", "{\"ref\":\"main\"}", token)
        } catch (e: IOException) {
            throw IllegalStateException("Нет ответа GitHub при запуске сервера (${e.javaClass.simpleName}). Запуск мог быть принят; проверьте Actions перед повтором.", e)
        }
        if (status == 401) {
            encrypted.edit().remove("token").commit()
            throw IllegalStateException("GitHub отклонил сохранённую авторизацию (HTTP 401). Повторный код нужен из-за отозванного или недействительного токена.")
        }
        if (status != 204) throw IllegalStateException("GitHub не запустил сервер (HTTP $status). Проверьте права GitHub и доступность workflow")
    }
}
