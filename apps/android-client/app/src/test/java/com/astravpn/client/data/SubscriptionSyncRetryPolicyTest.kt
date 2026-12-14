package com.astravpn.client.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSyncRetryPolicyTest {
    @Test
    fun retriesOnlyTransientFailuresWhenAndroidReportsAnInternetNetwork() {
        assertTrue(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = true, hasInternetNetwork = true))
        assertFalse(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = false, hasInternetNetwork = true))
        assertFalse(SubscriptionSyncRetryPolicy.shouldRetry(0, isTransientFailure = true, hasInternetNetwork = false))
    }

    @Test
    fun retryCountIsStrictlyBounded() {
        assertTrue(SubscriptionSyncRetryPolicy.shouldRetry(1, isTransientFailure = true, hasInternetNetwork = true))
        assertFalse(
            SubscriptionSyncRetryPolicy.shouldRetry(
                SubscriptionSyncRetryPolicy.MAX_AUTO_RETRIES,
                isTransientFailure = true,
                hasInternetNetwork = true
            )
        )
    }

    @Test
    fun retriesUseIncreasingButFiniteDelays() {
        assertEquals(1_000L, SubscriptionSyncRetryPolicy.delayBeforeRetry(1))
        assertEquals(2_500L, SubscriptionSyncRetryPolicy.delayBeforeRetry(2))
        assertEquals(0L, SubscriptionSyncRetryPolicy.delayBeforeRetry(3))
    }
}
