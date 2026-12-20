package com.astravpn.client.data

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSyncRetryPolicyTest {
    @Test
    fun classifiesWrappedNetworkErrorsAndOnlyTransientTlsHandshakeFailures() {
        assertTrue(IllegalStateException("wrapped", SocketTimeoutException()).isTransientNetworkFailure())
        assertTrue(IllegalStateException("wrapped", UnknownHostException()).isTransientNetworkFailure())
        assertTrue(SSLHandshakeException("Remote host terminated the handshake").isTransientNetworkFailure())
        assertFalse(SSLHandshakeException("certificate validation failed").isTransientNetworkFailure())
    }

    @Test
    fun classifiesNetworkTimeoutAndServerFailureAsTransientOnlyWhenAppropriate() {
        assertTrue(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = true))
        assertTrue(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = false, httpStatus = 408))
        assertTrue(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = false, httpStatus = 503))
        assertFalse(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = false, httpStatus = 401))
        assertFalse(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = false, httpStatus = 429))
        assertFalse(SubscriptionSyncRetryPolicy.isTransientFailure(networkFailure = false, httpStatus = null))
    }

    @Test
    fun retriesOnlyTransientFailuresWhenAndroidReportsAnInternetNetwork() {
        assertTrue(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = true, hasInternetNetwork = true))
        assertFalse(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = false, hasInternetNetwork = true))
        assertFalse(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = true, hasInternetNetwork = false))
    }

    @Test
    fun retryCountIsBoundedAndAllowsEachConfiguredAttempt() {
        val maxRetries = SubscriptionSyncRetryPolicy.MAX_AUTO_RETRIES
        for (retriesUsed in 0 until maxRetries) {
            assertTrue(
                "retry $retriesUsed should still be allowed",
                SubscriptionSyncRetryPolicy.shouldRetry(
                    retriesUsed,
                    isTransientFailure = true,
                    hasInternetNetwork = true
                )
            )
        }
        assertFalse(
            SubscriptionSyncRetryPolicy.shouldRetry(
                maxRetries,
                isTransientFailure = true,
                hasInternetNetwork = true
            )
        )
        assertFalse(
            SubscriptionSyncRetryPolicy.shouldRetry(-1, isTransientFailure = true, hasInternetNetwork = true)
        )
    }

    @Test
    fun retriesUseIncreasingButFiniteDelays() {
        assertEquals(1_000L, SubscriptionSyncRetryPolicy.delayBeforeRetry(1))
        assertEquals(2_500L, SubscriptionSyncRetryPolicy.delayBeforeRetry(2))
        assertEquals(5_000L, SubscriptionSyncRetryPolicy.delayBeforeRetry(3))
        assertEquals(10_000L, SubscriptionSyncRetryPolicy.delayBeforeRetry(4))
        assertEquals(0L, SubscriptionSyncRetryPolicy.delayBeforeRetry(0))
        assertEquals(0L, SubscriptionSyncRetryPolicy.delayBeforeRetry(5))
    }

    @Test
    fun recoveryPollsBackOffAndStayAtFiveMinutesMaximum() {
        assertEquals(30_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(0))
        assertEquals(30_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(1))
        assertEquals(60_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(2))
        assertEquals(120_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(3))
        assertEquals(240_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(4))
        assertEquals(300_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(5))
        assertEquals(300_000L, SubscriptionSyncRetryPolicy.recoveryPollDelayMs(100))
    }
}
