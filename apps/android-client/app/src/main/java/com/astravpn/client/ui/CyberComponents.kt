package com.astravpn.client.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max

// Cyber-Premium OLED Palette
val CyberBgTop = Color(0xFF050811)
val CyberBgBottom = Color(0xFF081226)
val CyberGlassFill = Color(0xCC0D162B)
val CyberGlassBorder = Color(0x2E38BDF8)
val CyberCyan = Color(0xFF22D3EE)
val CyberBlue = Color(0xFF3B82F6)
val CyberEmerald = Color(0xFF10B981)
val CyberEmeraldBright = Color(0xFF34D399)
val CyberTextMuted = Color(0xFF94A3B8)

fun countryCodeToFlag(cc: String): String {
    val clean = cc.trim().uppercase()
    if (clean.length != 2 || clean.any { it !in 'A'..'Z' }) return "🌐"
    val first = Character.toChars(0x1F1E6 + (clean[0] - 'A'))
    val second = Character.toChars(0x1F1E6 + (clean[1] - 'A'))
    return String(first) + String(second)
}

fun formatBytesCompact(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var idx = 0
    while (value >= 1024.0 && idx < units.lastIndex) {
        value /= 1024.0
        idx++
    }
    return if (idx == 0) "${bytes} B" else String.format("%.1f %s", value, units[idx])
}

fun formatSpeedCompact(bps: Long): String {
    return "${formatBytesCompact(bps)}/s"
}

fun formatDurationHms(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return String.format("%02d:%02d:%02d", h, m, s)
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    highlightBorder: Color = CyberGlassBorder,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xD9101B33), Color(0xCC0A1122))
                )
            )
            .border(1.dp, highlightBorder, RoundedCornerShape(20.dp))
            .padding(16.dp),
        content = content
    )
}

/**
 * Animated Neon Radar Orb for the main VPN Connect/Disconnect button.
 */
@Composable
fun CyberPowerOrb(
    isConnected: Boolean,
    isConnecting: Boolean,
    transportLabel: String,
    onClick: () -> Unit
) {
    val infinite = rememberInfiniteTransition(label = "orb")

    val radarWave1 by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave1"
    )
    val radarWave2 by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2400, delayMillis = 1200, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave2"
    )
    val sweepAngle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1400 else 5500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweep"
    )

    val primaryGlow = if (isConnected) CyberEmeraldBright else CyberCyan
    val secondaryGlow = if (isConnected) CyberEmerald else CyberBlue

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(230.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = size.minDimension * 0.31f

            // Ambient soft radial halo
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryGlow.copy(alpha = if (isConnected) 0.30f else 0.16f), Color.Transparent),
                    center = center,
                    radius = size.minDimension * 0.50f
                ),
                radius = size.minDimension * 0.50f,
                center = center
            )

            // Expanding radar waves when connected or connecting
            if (isConnected || isConnecting) {
                listOf(radarWave1, radarWave2).forEach { progress ->
                    val r = baseRadius + (size.minDimension * 0.18f) * progress
                    drawCircle(
                        color = primaryGlow.copy(alpha = (1f - progress) * 0.45f),
                        radius = r,
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }

            // Rotating cyber orbital arc
            rotate(degrees = sweepAngle, pivot = center) {
                drawCircle(
                    brush = Brush.sweepGradient(
                        0.0f to Color.Transparent,
                        0.55f to secondaryGlow.copy(alpha = 0.25f),
                        0.85f to primaryGlow.copy(alpha = 0.90f),
                        1.0f to Color.Transparent,
                        center = center
                    ),
                    radius = baseRadius + 10.dp.toPx(),
                    center = center,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // Core Interactive Button Sphere
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(144.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        colors = if (isConnected) {
                            listOf(Color(0xFF064E3B), Color(0xFF059669), Color(0xFF10B981))
                        } else {
                            listOf(Color(0xFF0F172A), Color(0xFF1E3A8A), Color(0xFF0891B2))
                        }
                    )
                )
                .border(
                    width = 2.dp,
                    brush = Brush.linearGradient(
                        listOf(primaryGlow, secondaryGlow.copy(alpha = 0.4f))
                    ),
                    shape = CircleShape
                )
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                // Vector Power Icon drawn crisp on Canvas
                Canvas(modifier = Modifier.size(34.dp)) {
                    val stroke = 3.2.dp.toPx()
                    val r = size.minDimension * 0.38f
                    val c = Offset(size.width / 2f, size.height / 2f + 2.dp.toPx())
                    drawArc(
                        color = Color.White,
                        startAngle = -55f,
                        sweepAngle = 290f,
                        useCenter = false,
                        topLeft = Offset(c.x - r, c.y - r),
                        size = androidx.compose.ui.geometry.Size(r * 2, r * 2),
                        style = Stroke(width = stroke, cap = StrokeCap.Round)
                    )
                    drawLine(
                        color = Color.White,
                        start = Offset(c.x, c.y - r - 3.dp.toPx()),
                        end = Offset(c.x, c.y - 1.dp.toPx()),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        isConnecting -> "СВЯЗЬ..."
                        isConnected -> "ЗАЩИЩЕНО"
                        else -> "ПУСК"
                    },
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.2.sp
                )
                Text(
                    text = transportLabel,
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

/**
 * Real-time dual-line Canvas sparkline showing Download (RX) & Upload (TX) throughput.
 */
@Composable
fun LiveTrafficSparkline(
    rxHistory: List<Long>,
    txHistory: List<Long>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Subtle horizontal grid lines
        for (i in 1..2) {
            val y = h * (i / 3f)
            drawLine(
                color = Color(0x1F94A3B8),
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1.dp.toPx()
            )
        }

        val maxSample = max(
            1024L,
            max(rxHistory.maxOrNull() ?: 0L, txHistory.maxOrNull() ?: 0L)
        ).toFloat() * 1.15f

        fun drawSeries(samples: List<Long>, lineColor: Color, fillTop: Color) {
            if (samples.size < 2) return
            val stepX = w / (samples.size - 1).coerceAtLeast(1)
            val linePath = Path()
            val fillPath = Path()

            samples.forEachIndexed { idx, v ->
                val x = idx * stepX
                val y = h - 4.dp.toPx() - (v.toFloat() / maxSample) * (h - 10.dp.toPx())
                if (idx == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, h)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(w, h)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(listOf(fillTop, Color.Transparent))
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        drawSeries(rxHistory, CyberEmeraldBright, CyberEmeraldBright.copy(alpha = 0.24f))
        drawSeries(txHistory, CyberCyan, CyberCyan.copy(alpha = 0.18f))
    }
}
