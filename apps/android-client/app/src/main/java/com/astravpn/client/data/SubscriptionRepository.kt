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

data class SubscriptionManifest(
    val subscriptionToken: String,
    val userName: String,
    val allowed: Boolean,
    val blockReason: String,
    val assignedIp: String,
    val trafficUsedBytes: Long,
    val trafficLimitBytes: Long,
    val recommendedNodeId: String,
    val nodes: List<VpnNodeItem>
)

class SubscriptionRepository {

    /**
     * Fetches the multi-server subscription manifest from Control Plane via Go mobilecore SDK.
     */
    suspend fun loadSubscription(controlPlaneUrl: String, subToken: String): Result<SubscriptionManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = if (controlPlaneUrl.startsWith("http://") || controlPlaneUrl.startsWith("https://")) {
                    controlPlaneUrl
                } else {
                    "https://$controlPlaneUrl"
                }
                val rawJson = Mobilecore.fetchSubscriptionManifest(url, subToken)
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
                        countryCode = n.optString("country_code", "SE"),
                        status = n.optString("status", "online"),
                        loadPercent = n.optInt("load_percent", 10),
                        latencyMs = n.optInt("latency_ms", 20),
                        astraUri = n.optString("astra_uri")
                    )
                )
            }
        }

        return SubscriptionManifest(
            subscriptionToken = root.optString("subscription_token"),
            userName = root.optString("user_name"),
            allowed = root.optBoolean("allowed", true),
            blockReason = root.optString("block_reason"),
            assignedIp = root.optString("assigned_ip"),
            trafficUsedBytes = root.optLong("traffic_used_bytes", 0L),
            trafficLimitBytes = root.optLong("traffic_limit_bytes", 0L),
            recommendedNodeId = root.optString("recommended_node_id"),
            nodes = nodes
        )
    }
}
