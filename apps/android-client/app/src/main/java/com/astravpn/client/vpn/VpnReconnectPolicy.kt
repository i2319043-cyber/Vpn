package com.astravpn.client.vpn

/** Pure decisions shared by the Android service and JVM unit tests. */
internal object VpnReconnectPolicy {
    fun shouldWakeRetryLoop(
        userRequestedStop: Boolean,
        hasSavedProfile: Boolean,
        tunnelConnected: Boolean
    ): Boolean = !userRequestedStop && hasSavedProfile && !tunnelConnected

    fun nextDelayAfterFailure(currentDelayMs: Long, networkChanged: Boolean): Long =
        if (networkChanged) INITIAL_RETRY_DELAY_MS else (currentDelayMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)

    const val INITIAL_RETRY_DELAY_MS = 2_000L
    const val MAX_RETRY_DELAY_MS = 30_000L
}
