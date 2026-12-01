package com.astravpn.client.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobilecore.Mobilecore
import org.json.JSONObject

data class VpnNodeItem(
    val id: String,
    val name: String,
    val region: String,
    val countryCode: String,
    val status: String,
    val loadPercent: Int,
    val latencyMs: Int,
    val astraUri: String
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
    val maxDevices: Int,
    val devicesUsed: Int,
    val devices: List<BoundDeviceItem>,
    val appUpdate: AppUpdateMetadata?,
    val recommendedNodeId: String,
    val nodes: List<VpnNodeItem>
)

class SubscriptionRepository {

    companion object {
        const val APP_VERSION_CODE = 4
        const val APP_VERSION_NAME = "2.2.0"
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
     * Fetches the multi-server subscription manifest while registering/verifying this smartphone
     * against the per-subscription Device Limit (max 3 devices).
     */
    suspend fun loadSubscription(
        controlPlaneUrl: String,
        subToken: String,
        deviceId: String = "",
        deviceName: String = ""
    ): Result<SubscriptionManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val rawJson = Mobilecore.fetchSubscriptionManifestWithDevice(
                    normalizeUrl(controlPlaneUrl),
                    subToken,
                    deviceId,
                    deviceName,
                    APP_VERSION_NAME
                )
                parseManifestJson(rawJson)
            }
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
                val rawJson = Mobilecore.resetSubscriptionDevices(
                    normalizeUrl(controlPlaneUrl),
                    subToken,
                    keepDeviceId,
                    keepDeviceName
                )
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
                nodes.add(
                    VpnNodeItem(
                        id = n.optString("id"),
                        name = n.optString("name"),
                        region = n.optString("region"),
                        countryCode = n.optString("country_code", "NL"),
                        status = n.optString("status", "online"),
                        loadPercent = n.optInt("load_percent", 10),
                        latencyMs = n.optInt("latency_ms", 20),
                        astraUri = n.optString("astra_uri")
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
            maxDevices = root.optInt("max_devices", 3),
            devicesUsed = root.optInt("devices_used", devs.size),
            devices = devs,
            appUpdate = appUpdate,
            recommendedNodeId = root.optString("recommended_node_id"),
            nodes = nodes
        )
    }
}
