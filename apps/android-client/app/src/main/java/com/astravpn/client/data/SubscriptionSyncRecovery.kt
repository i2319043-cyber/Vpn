package com.astravpn.client.data

/** Thread-safe admission gate: only one control-plane subscription request may be active. */
internal class SubscriptionSyncGate {
    private var inFlight = false

    @Synchronized
    fun tryStart(): Boolean {
        if (inFlight) return false
        inFlight = true
        return true
    }

    @Synchronized
    fun finish() {
        inFlight = false
    }
}

/**
 * Allows one retry after the default network changes or becomes validated again. The caller
 * supplies Android Network objects in production and simple IDs in unit tests.
 */
internal class NetworkRestoreRetryGate<T : Any>(
    private val networkAtFailure: T?,
    initiallyValidated: Boolean
) {
    private var lastValidated = initiallyValidated
    private var retryScheduled = false

    @Synchronized
    fun shouldScheduleRetry(
        network: T,
        hasInternet: Boolean,
        isValidated: Boolean
    ): Boolean {
        val networkChanged = networkAtFailure == null || network != networkAtFailure
        val becameValidated = network == networkAtFailure && !lastValidated && isValidated
        if (network == networkAtFailure) lastValidated = isValidated

        if (!hasInternet || !isValidated || retryScheduled || (!networkChanged && !becameValidated)) {
            return false
        }
        retryScheduled = true
        return true
    }

    /** The scheduled retry was cancelled because the active route stopped being usable. */
    @Synchronized
    fun resetScheduledRetry() {
        retryScheduled = false
    }
}

/** A successful allowed sync must replace, not preserve, a stale offline/network banner. */
internal fun subscriptionSuccessBanner(isAllowed: Boolean, accessMessage: String): String? =
    if (isAllowed) null else accessMessage
