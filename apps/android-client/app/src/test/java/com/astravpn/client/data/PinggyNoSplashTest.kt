package com.astravpn.client.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PinggyNoSplashTest {
    @Test
    fun sendsHeaderForPinggyFreeNetHostnames() {
        val expected = "X-Pinggy-No-Splash: true\r\n"

        assertEquals(expected, pinggyNoSplashHeader("lovtx-135-232-208-178.free.pinggy.net"))
        assertEquals(expected, pinggyNoSplashHeader("free.pinggy.net"))
        assertEquals(expected, pinggyNoSplashHeader("NODE.FREE.PINGGY.NET."))
    }

    @Test
    fun retainsPinggyFreeLinkSupport() {
        val expected = "X-Pinggy-No-Splash: true\r\n"

        assertEquals(expected, pinggyNoSplashHeader("pinggy-free.link"))
        assertEquals(expected, pinggyNoSplashHeader("node.pinggy-free.link"))
    }

    @Test
    fun doesNotMatchLookalikeOrNonFreeDomains() {
        assertEquals("", pinggyNoSplashHeader("ordinary.example.com"))
        assertEquals("", pinggyNoSplashHeader("notfree.pinggy.net.example.com"))
        assertEquals("", pinggyNoSplashHeader("notpinggy-free.link.example.com"))
        assertEquals("", pinggyNoSplashHeader("node.pinggy.net"))
    }
}
