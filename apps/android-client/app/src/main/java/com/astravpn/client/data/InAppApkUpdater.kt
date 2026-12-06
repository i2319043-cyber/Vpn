package com.astravpn.client.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.astravpn.client.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object InAppApkUpdater {

    /**
     * Commercial edition: updates ALWAYS come from the operator's own Control Plane
     * (`GET /download/AstraVPN.apk`), never from a third-party host.
     * Demo edition (owner's lab): keep GitHub Releases discovery so the testbench self-updates.
     */
    private const val GITHUB_LATEST_RELEASE_API =
        "https://api.github.com/repos/i2319043-cyber/Vpn/releases/tags/latest-apk"
    private const val GITHUB_DIRECT_APK_URL =
        "https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/AstraVPN-Android.apk"

    /** Absolute fallback for a self-hosted download URL served by the Control Plane. */
    fun resolveSelfHostedUrl(baseUrl: String, path: String): String {
        val cleanPath = path.ifBlank { "/download/AstraVPN.apk" }
        if (cleanPath.startsWith("http://") || cleanPath.startsWith("https://")) return cleanPath
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return ""
        return base + "/" + cleanPath.trimStart('/')
    }

    /**
     * Checks the Control Plane's advertised update first; on the demo edition also probes
     * GitHub Releases when no Control Plane is configured yet.
     */
    suspend fun checkUpdateAvailable(
        manifestUpdate: AppUpdateMetadata?,
        controlPlaneUrl: String = ""
    ): AppUpdateMetadata? = withContext(Dispatchers.IO) {
        // Strictly greater, compared against the number the APK was actually built with.
        // Previously this compared against a hand-typed constant that had already drifted from
        // versionCode in build.gradle.kts, so the app advertised an "update" to itself. The
        // version now comes from BuildConfig, which makes such a drift impossible.
        val installedCode = SubscriptionRepository.APP_VERSION_CODE
        if (manifestUpdate != null && manifestUpdate.latestVersionCode > installedCode) {
            val url = when {
                manifestUpdate.apkDownloadUrl.isBlank() -> resolveSelfHostedUrl(controlPlaneUrl, "/download/AstraVPN.apk")
                manifestUpdate.apkDownloadUrl.startsWith("http") -> manifestUpdate.apkDownloadUrl
                else -> resolveSelfHostedUrl(controlPlaneUrl, manifestUpdate.apkDownloadUrl)
            }
            return@withContext if (url.isBlank()) null else manifestUpdate.copy(apkDownloadUrl = url)
        }
        if (BuildConfig.IS_COMMERCIAL) {
            // No GitHub dependency in the production product.
            return@withContext null
        }
        runCatching {
            val conn = (URL(GITHUB_LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val bodyNotes = json.optString("body", "")
                // Optional marker in release notes: [versionCode=5]
                val match = Regex("""\[versionCode=(\d+)]""").find(bodyNotes)
                val remoteCode = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (remoteCode > installedCode) {
                    return@runCatching AppUpdateMetadata(
                        latestVersionCode = remoteCode,
                        latestVersionName = json.optString("name", "Новая версия"),
                        apkDownloadUrl = GITHUB_DIRECT_APK_URL,
                        releaseNotes = bodyNotes
                    )
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Downloads the fresh APK into cacheDir with live percentage progress and launches
     * the system Android Package Installer via FileProvider.
     */
    suspend fun downloadAndInstallApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val fallback = if (BuildConfig.IS_COMMERCIAL) "" else GITHUB_DIRECT_APK_URL
            val targetUrl = downloadUrl.ifBlank { fallback }
            require(targetUrl.isNotBlank()) { "Не указан адрес обновления на сервере" }

            val targetDir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
            val apkFile = File(targetDir, "AstraVPN-update.apk")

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
                            onProgress(((downloaded * 100L) / totalLen).toInt().coerceIn(1, 100))
                        }
                    }
                }
            }

            val contentUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
        }
    }
}
