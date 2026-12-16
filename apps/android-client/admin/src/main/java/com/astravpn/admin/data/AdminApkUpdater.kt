package com.astravpn.admin.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.astravpn.admin.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class AdminAppUpdateInfo(
    val latestVersionCode: Int,
    val latestVersionName: String,
    val apkDownloadUrl: String,
    val releaseNotes: String
)

object AdminApkUpdater {

    const val ADMIN_VERSION_CODE = 11
    const val ADMIN_VERSION_NAME = "2.4.1"

    private const val GITHUB_LATEST_RELEASE_API =
        "https://api.github.com/repos/i2319043-cyber/Vpn/releases/tags/latest-apk"
    private const val GITHUB_DIRECT_ADMIN_APK_URL =
        "https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/AstraVPN-Admin.apk"

    /** Commercial Admin always updates from the operator's own Control Plane (`/download/AstraVPN-Admin.apk`). */
    fun resolveSelfHostedUrl(baseUrl: String, path: String): String {
        val cleanPath = path.ifBlank { "/download/AstraVPN-Admin.apk" }
        if (cleanPath.startsWith("http://") || cleanPath.startsWith("https://")) return cleanPath
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return ""
        return base + "/" + cleanPath.trimStart('/')
    }

    suspend fun checkAdminUpdate(baseUrl: String): AdminAppUpdateInfo? = withContext(Dispatchers.IO) {
        // 1. Control Plane `/api/admin/v1/app-update` — the only source in the commercial build
        if (baseUrl.isNotBlank() && !LocalDemoAdminBackend.isDemoUrl(baseUrl)) {
            val fromCp = runCatching {
                val normalized = if (baseUrl.startsWith("http")) baseUrl.trimEnd('/') else "http://${baseUrl.trimEnd('/')}"
                val u = "$normalized/api/admin/v1/app-update"
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                if (conn.responseCode == 200) {
                    val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    val code = j.optInt("latest_version_code", 0)
                    if (code > ADMIN_VERSION_CODE) {
                        val rawUrl = j.optString("apk_download_url", "")
                        val resolved = when {
                            rawUrl.isBlank() -> resolveSelfHostedUrl(normalized, "/download/AstraVPN-Admin.apk")
                            rawUrl.startsWith("http") -> rawUrl
                            else -> resolveSelfHostedUrl(normalized, rawUrl)
                        }
                        return@runCatching AdminAppUpdateInfo(
                            latestVersionCode = code,
                            latestVersionName = j.optString("latest_version_name", ""),
                            apkDownloadUrl = resolved,
                            releaseNotes = j.optString("release_notes", "")
                        )
                    }
                }
                null
            }.getOrNull()
            if (fromCp != null) return@withContext fromCp
        }

        // 2. Demo (owner's lab) edition keeps the GitHub Releases marker [adminVersionCode=N]
        if (BuildConfig.IS_COMMERCIAL) return@withContext null
        runCatching {
            val conn = (URL(GITHUB_LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            if (conn.responseCode == 200) {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val body = json.optString("body", "")
                val match = Regex("""\[adminVersionCode=(\d+)]""").find(body)
                val remoteCode = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (remoteCode > ADMIN_VERSION_CODE) {
                    return@withContext AdminAppUpdateInfo(
                        latestVersionCode = remoteCode,
                        latestVersionName = json.optString("name", "Обновление Admin APK"),
                        apkDownloadUrl = GITHUB_DIRECT_ADMIN_APK_URL,
                        releaseNotes = body
                    )
                }
            }
            null
        }.getOrNull()
    }

    suspend fun downloadAndInstallAdminApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fallback = if (BuildConfig.IS_COMMERCIAL) "" else GITHUB_DIRECT_ADMIN_APK_URL
            val targetUrl = downloadUrl.ifBlank { fallback }
            require(targetUrl.isNotBlank()) { "Сервер не сообщил адрес обновления Admin APK" }

            val targetDir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
            val apkFile = File(targetDir, "AstraVPN-Admin-update.apk")

            var currentUrl = targetUrl
            var redirects = 0
            var conn: HttpURLConnection
            while (true) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                val code = conn.responseCode
                if (code in 301..308 && redirects < 5) {
                    currentUrl = conn.getHeaderField("Location") ?: break
                    redirects++
                } else {
                    break
                }
            }

            val totalLen = conn.contentLengthLong
            conn.inputStream.use { input ->
                apkFile.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        if (totalLen > 0) {
                            onProgress(((downloaded * 100L) / totalLen).toInt().coerceIn(1, 99))
                        }
                    }
                }
            }
            onProgress(100)

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        }
    }
}
