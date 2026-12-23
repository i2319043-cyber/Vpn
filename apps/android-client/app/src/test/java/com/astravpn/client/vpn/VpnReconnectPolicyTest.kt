package com.astravpn.client.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnReconnectPolicyTest {
    @Test
    fun networkEventsWakeOnlyAnActiveSessionThatIsNotConnected() {
        assertTrue(
            VpnReconnectPolicy.shouldWakeRetryLoop(
                userRequestedStop = false,
                hasSavedProfile = true,
                tunnelConnected = false
            )
        )
        assertFalse(
            VpnReconnectPolicy.shouldWakeRetryLoop(
                userRequestedStop = true,
                hasSavedProfile = true,
                tunnelConnected = false
            )
        )
        assertFalse(
            VpnReconnectPolicy.shouldWakeRetryLoop(
                userRequestedStop = false,
                hasSavedProfile = false,
                tunnelConnected = false
            )
        )
        assertFalse(
            VpnReconnectPolicy.shouldWakeRetryLoop(
                userRequestedStop = false,
                hasSavedProfile = true,
                tunnelConnected = true
            )
        )
    }

    @Test
    fun reconnectDelayGrowsToThirtySecondsAndResetsOnNetworkRecovery() {
        assertEquals(4_000L, VpnReconnectPolicy.nextDelayAfterFailure(2_000L, networkChanged = false))
        assertEquals(30_000L, VpnReconnectPolicy.nextDelayAfterFailure(20_000L, networkChanged = false))
        assertEquals(2_000L, VpnReconnectPolicy.nextDelayAfterFailure(30_000L, networkChanged = true))
    }
}
