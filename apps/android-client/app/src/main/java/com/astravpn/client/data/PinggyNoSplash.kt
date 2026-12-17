package com.astravpn.client.data

import java.util.Locale

/** Returns the Pinggy bypass header only for Pinggy Free host suffixes. */
internal fun pinggyNoSplashHeader(host: String): String {
    val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    val isPinggyFreeHost = normalized == "pinggy-free.link" ||
        normalized.endsWith(".pinggy-free.link") ||
        normalized == "free.pinggy.net" ||
        normalized.endsWith(".free.pinggy.net")
    return if (isPinggyFreeHost) "X-Pinggy-No-Splash: true\r\n" else ""
}
