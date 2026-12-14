package com.astravpn.client.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.astravpn.client.vpn.TunnelRuntimeStats
import java.io.File
import java.io.FileOutputStream
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Pixel-checks the state glow and keeps full-screen/cube PNGs as CI review artifacts. */
@RunWith(AndroidJUnit4::class)
class TunnelVisualScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun vpnToggleRunsWithoutWaitingForTheDecorativeDiceRoll() {
        composeRule.mainClock.autoAdvance = false
        var toggleCount = 0

        composeRule.setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = CyberCyan,
                    secondary = CyberEmeraldBright,
                    background = CyberBgTop,
                    surface = CyberPanelSurface,
                    error = CyberRed
                )
            ) {
                Box(Modifier.fillMaxSize().background(CyberBgTop)) {
                    CyberPowerOrb(
                        isConnected = false,
                        isConnecting = false,
                        transportLabel = "АВТО-РЕЖИМ",
                        diceAnimationEnabled = true,
                        onClick = { toggleCount++ }
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription(
            label = "Подключить VPN"
        ).performClick()
        composeRule.runOnIdle {
            assertEquals("VPN action must be dispatched before the die animation completes", 1, toggleCount)
        }
    }

    @Test
    fun capturesAndChecksCoreDashboardAndCubeStates() {
        composeRule.mainClock.autoAdvance = false
        val states = listOf(
            VisualState(
                name = "off",
                tunnelState = "DISCONNECTED",
                title = "VPN выключен",
                actionLabel = "Подключить VPN",
                expectedAccent = ExpectedAccent.CALM_BLUE
            ),
            VisualState(
                name = "connecting",
                tunnelState = "CONNECTING",
                title = "Устанавливаем туннель…",
                actionLabel = "Отменить подключение VPN",
                expectedAccent = ExpectedAccent.SOFT_AMBER
            ),
            VisualState(
                name = "connected",
                tunnelState = "CONNECTED",
                title = "Туннель подключён",
                actionLabel = "Отключить VPN",
                expectedAccent = ExpectedAccent.PROTECTED_GREEN
            ),
            VisualState(
                name = "signal-lost",
                tunnelState = "CONNECTED",
                serverSilenceSec = 30L,
                title = "Сервер не отвечает",
                actionLabel = "Отключить VPN",
                expectedAccent = ExpectedAccent.SOFT_AMBER
            ),
            VisualState(
                name = "error",
                tunnelState = "ERROR",
                detail = "timeout",
                title = "Ошибка соединения",
                actionLabel = "Подключить VPN",
                expectedAccent = ExpectedAccent.ERROR_RED
            )
        )
        val currentState = mutableStateOf(states.first())

        composeRule.setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = CyberCyan,
                    secondary = CyberEmeraldBright,
                    background = CyberBgTop,
                    surface = CyberPanelSurface,
                    error = CyberRed
                )
            ) {
                Box(Modifier.fillMaxSize().background(CyberBgTop)) {
                    TunnelDashboardTab(
                        tunnelStats = TunnelRuntimeStats(
                            state = currentState.value.tunnelState,
                            detail = currentState.value.detail,
                            uptimeSec = 125L,
                            serverSilenceSec = currentState.value.serverSilenceSec
                        ),
                        selectedNode = null,
                        manifest = null,
                        livePingMs = null,
                        controlPlaneCheck = ServiceCheckStatus(),
                        subscriptionCheck = ServiceCheckStatus(),
                        locationCheck = ServiceCheckStatus(),
                        isCheckingConnection = false,
                        onCheckConnection = {},
                        nodeCount = 0,
                        onOpenRenew = {},
                        onOpenSupport = {},
                        transportMode = "auto",
                        diceAnimationEnabled = false,
                        rxHistory = List(32) { 0L },
                        txHistory = List(32) { 0L },
                        quotaUsedBytes = 0L,
                        quotaLimitBytes = 0L,
                        quotaResetAt = "",
                        planName = "",
                        planIsTrial = false,
                        isSyncing = false,
                        onTogglePower = {},
                        onChangeTransport = {},
                        onOpenLocations = {},
                        onCopyIp = {},
                        onRefreshSubscription = {},
                        onOpenProfile = {},
                        onScanQr = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(600L)

        val externalFiles = requireNotNull(
            InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        ) { "Android external files directory is not available" }
        val snapshotDirectory = File(externalFiles, "visual-snapshots")
        if (snapshotDirectory.exists()) {
            assertTrue("old screenshots should be removable", snapshotDirectory.deleteRecursively())
        }
        assertTrue("screenshot directory should be available", snapshotDirectory.mkdirs() || snapshotDirectory.isDirectory)

        states.forEachIndexed { index, state ->
            if (index > 0) {
                composeRule.runOnIdle { currentState.value = state }
                composeRule.mainClock.advanceTimeBy(600L)
                composeRule.waitForIdle()
            }

            composeRule.onNodeWithText(state.title).assertExists()
            val dashboardImage = composeRule.onRoot().captureToImage()
            assertTrue("dashboard screenshot should have content", dashboardImage.width > 0 && dashboardImage.height > 0)
            saveScreenshot(snapshotDirectory, "dashboard-${state.name}.png", dashboardImage)

            val cubeImage = composeRule.onNodeWithContentDescription(
                label = state.actionLabel
            ).captureToImage()
            assertHasExpectedStateAccent(cubeImage, state.expectedAccent, state.name)
            saveScreenshot(snapshotDirectory, "cube-${state.name}.png", cubeImage)
        }
    }

    private fun assertHasExpectedStateAccent(
        image: ImageBitmap,
        expectedAccent: ExpectedAccent,
        stateName: String
    ) {
        val pixels = image.toPixelMap()
        val centerX = pixels.width / 2
        val centerY = pixels.height / 2
        val radius = (minOf(pixels.width, pixels.height) * 0.40f).roundToInt()
        var matchingPixels = 0

        // Sample the state ring around the die rather than depending on one antialiased pixel.
        for (degrees in 0 until 360 step 8) {
            val radians = Math.toRadians(degrees.toDouble())
            for (radiusOffset in -2..2) {
                val sampleRadius = radius + radiusOffset
                val x = centerX + (cos(radians) * sampleRadius).roundToInt()
                val y = centerY + (sin(radians) * sampleRadius).roundToInt()
                if (x !in 0 until pixels.width || y !in 0 until pixels.height) continue
                if (expectedAccent.matches(pixels[x, y])) matchingPixels++
            }
        }

        assertTrue(
            "'$stateName' screenshot should contain the expected ${expectedAccent.name} state glow; " +
                "found $matchingPixels matching ring pixels in ${pixels.width}x${pixels.height}",
            matchingPixels >= 6
        )
    }

    private fun ExpectedAccent.matches(color: Color): Boolean = when (this) {
        ExpectedAccent.CALM_BLUE -> color.blue > color.green * 1.08f && color.green > color.red * 1.08f
        ExpectedAccent.PROTECTED_GREEN -> color.green > color.red * 1.2f && color.green > color.blue * 1.2f
        ExpectedAccent.SOFT_AMBER -> color.red > color.green * 1.05f && color.green > color.blue * 1.1f
        ExpectedAccent.ERROR_RED -> color.red > color.green * 1.15f && color.red > color.blue * 1.1f
    }

    private fun saveScreenshot(directory: File, name: String, image: ImageBitmap) {
        val file = File(directory, name)
        FileOutputStream(file).use { output ->
            assertTrue("could not save screenshot ${file.name}", image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private data class VisualState(
        val name: String,
        val tunnelState: String,
        val title: String,
        val actionLabel: String,
        val expectedAccent: ExpectedAccent,
        val serverSilenceSec: Long = -1L,
        val detail: String = ""
    )

    private enum class ExpectedAccent {
        CALM_BLUE,
        PROTECTED_GREEN,
        SOFT_AMBER,
        ERROR_RED
    }
}
