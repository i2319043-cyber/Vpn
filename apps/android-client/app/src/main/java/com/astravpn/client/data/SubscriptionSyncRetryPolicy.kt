package com.astravpn.client.data

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Bounded retry policy for temporary subscription-sync failures. */
internal fun Throwable.isTransientNetworkFailure(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth++ < 8) {
        val cause = current
        when (cause) {
            is SocketTimeoutException,
            is ConnectException,
            is NoRouteToHostException,
            is SocketException,
            is UnknownHostException -> return true
            is SSLException -> {
                val message = cause.message.orEmpty()
                if (listOf(
                        "timed out",
                        "connection reset",
                        "unexpected eof",
                        "remote host terminated the handshake",
                        "broken pipe",
                        "connection closed"
                    ).any { message.contains(it, ignoreCase = true) }
                ) return true
            }
        }
        current = cause.cause
    }
    return false
}

internal object SubscriptionSyncRetryPolicy {
    // Four extra tries, with a bounded 1 / 2.5 / 5 / 10 second backoff. Route changes and
    // sparse recovery polls handle failures that outlast this immediate burst.
    const val MAX_AUTO_RETRIES = 4

    private val retryDelaysMs = longArrayOf(1_000L, 2_500L, 5_000L, 10_000L)

    fun isTransientFailure(networkFailure: Boolean, httpStatus: Int? = null): Boolean =
        networkFailure || httpStatus == 408 || httpStatus?.let { it in 500..599 } == true

    fun shouldRetry(
        retriesUsed: Int,
        isTransientFailure: Boolean,
        hasInternetNetwork: Boolean
    ): Boolean =
        isTransientFailure && hasInternetNetwork && retriesUsed in 0 until MAX_AUTO_RETRIES

    fun delayBeforeRetry(retryNumber: Int): Long =
        retryDelaysMs.getOrNull(retryNumber - 1) ?: 0L

    /** Slow background re-checks after the short burst, capped to avoid keeping the radio busy. */
    fun recoveryPollDelayMs(recoveryRound: Int): Long {
        if (recoveryRound <= 1) return 30_000L
        val doubled = 30_000L shl (recoveryRound - 1).coerceAtMost(4)
        return doubled.coerceAtMost(300_000L)
    }
}
