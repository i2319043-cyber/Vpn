package com.astravpn.client.data

/** Bounded retry policy for temporary subscription-sync failures. */
internal object SubscriptionSyncRetryPolicy {
    const val MAX_AUTO_RETRIES = 2

    fun shouldRetry(
        retriesUsed: Int,
        isTransientFailure: Boolean,
        hasInternetNetwork: Boolean
    ): Boolean =
        isTransientFailure && hasInternetNetwork && retriesUsed < MAX_AUTO_RETRIES

    fun delayBeforeRetry(retryNumber: Int): Long = when (retryNumber) {
        1 -> 1_000L
        2 -> 2_500L
        else -> 0L
    }
}
