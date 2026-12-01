package com.astravpn.client.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object InAppApkUpdater {

    private const val GITHUB_LATEST_RELEASE_API =
        "https://api.github.com/repos/i2319043-cyber/Vpn/releases/tags/latest-apk"
    private const val DIRECT_APK_URL =
        "https://github.com/i2319043-cyber/Vpn/releases/download/latest-apk/AstraVPN-Android.apk"

    /**
     * Checks GitHub Releases if the user hasn't connected a Control Plane yet,
     * or returns the Control Plane's advertised update info when newer than current versionCode.
     */
    suspend fun checkUpdateAvailable(manifestUpdate: AppUpdateMetadata?): AppUpdateMetadata? =
        withContext(Dispatchers.IO) {
            if (manifestUpdate != null && manifestUpdate.latestVersionCode > SubscriptionRepository.APP_VERSION_CODE) {
                return@withContext manifestUpdate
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
                    if (remoteCode > SubscriptionRepository.APP_VERSION_CODE) {
                        return@withContext AppUpdateMetadata(
                            latestVersionCode = remoteCode,
                            latestVersionName = json.optString("name", "Новая версия"),
                            apkDownloadUrl = DIRECT_APK_URL,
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
            val targetDir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
            val apkFile = File(targetDir, "AstraVPN-update.apk")

            var currentUrl = downloadUrl.ifBlank { DIRECT_APK_URL }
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
