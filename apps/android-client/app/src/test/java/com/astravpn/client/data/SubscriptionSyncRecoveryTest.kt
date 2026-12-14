package com.astravpn.client.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSyncRecoveryTest {
    @Test
    fun onlyOneSubscriptionRequestCanBeStartedAtATime() {
        val gate = SubscriptionSyncGate()
        val contenderCount = 8
        val ready = CountDownLatch(contenderCount)
        val startTogether = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(contenderCount)

        try {
            val attempts = (0 until contenderCount).map {
                executor.submit<Boolean> {
                    ready.countDown()
                    startTogether.await(5, TimeUnit.SECONDS)
                    gate.tryStart()
                }
            }
            assertTrue("all request attempts should be ready", ready.await(5, TimeUnit.SECONDS))
            startTogether.countDown()
            val acceptedRequests = attempts.count { it.get(5, TimeUnit.SECONDS) }
            assertEquals("parallel callers must share one in-flight request", 1, acceptedRequests)

            gate.finish()
            assertTrue("a new request is allowed after completion", gate.tryStart())
        } finally {
            startTogether.countDown()
            gate.finish()
            executor.shutdownNow()
        }
    }

    @Test
    fun validatedCellularNetworkSchedulesExactlyOneRecoveryRetry() {
        val gate = NetworkRestoreRetryGate(networkAtFailure = "wifi", initiallyValidated = true)

        assertFalse(gate.shouldScheduleRetry("cellular", hasInternet = false, isValidated = true))
        assertFalse(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = false))
        assertTrue(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = true))
        assertFalse(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = true))
    }

    @Test
    fun revalidatedOriginalNetworkCanScheduleRecovery() {
        val gate = NetworkRestoreRetryGate(networkAtFailure = "cellular", initiallyValidated = false)

        assertFalse(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = false))
        assertTrue(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = true))
    }

    @Test
    fun retryCanBeRescheduledIfTheNewRouteDropsBeforeTheRequestStarts() {
        val gate = NetworkRestoreRetryGate(networkAtFailure = "wifi", initiallyValidated = true)

        assertTrue(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = true))
        gate.resetScheduledRetry()
        assertTrue(gate.shouldScheduleRetry("cellular", hasInternet = true, isValidated = true))
    }

    @Test
    fun successfulAllowedSyncClearsThePreviousNetworkBanner() {
        var statusBanner: String? = "Нет ответа от сервера управления"
        assertEquals("Нет ответа от сервера управления", statusBanner)

        statusBanner = subscriptionSuccessBanner(
            isAllowed = true,
            accessMessage = "Доступ по подписке приостановлен"
        )

        assertNull(statusBanner)
    }

    @Test
    fun successfulButDeniedSyncKeepsAnActionableBanner() {
        val warning = "Доступ по подписке приостановлен"

        assertEquals(warning, subscriptionSuccessBanner(isAllowed = false, accessMessage = warning))
    }
}
