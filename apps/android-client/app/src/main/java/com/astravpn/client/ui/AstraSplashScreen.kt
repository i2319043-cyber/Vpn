package com.astravpn.client.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Full-screen animated Cyber-Premium boot splash screen shown when AstraVPN launches.
 */
@Composable
fun AstraSplashOverlay(visible: Boolean) {
    AnimatedVisibility(
        visible = visible,
        exit = fadeOut(animationSpec = tween(520, easing = FastOutSlowInEasing)) +
            scaleOut(targetScale = 1.08f, animationSpec = tween(520, easing = FastOutSlowInEasing))
    ) {
        val infinite = rememberInfiniteTransition(label = "splash")
        val ringSpin by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(3200, easing = LinearEasing)),
            label = "spin"
        )
        val counterSpin by infinite.animateFloat(
            initialValue = 360f,
            targetValue = 0f,
            animationSpec = infiniteRepeatable(tween(4800, easing = LinearEasing)),
            label = "cspin"
        )
        val pulse by infinite.animateFloat(
            initialValue = 0.94f,
            targetValue = 1.06f,
            animationSpec = infiniteRepeatable(
                animation = tween(1100, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse"
        )

        var bootProgress by remember { mutableStateOf(0.08f) }
        var bootStageText by remember { mutableStateOf("ИНИЦИАЛИЗАЦИЯ ЯДРА GO...") }

        LaunchedEffect(Unit) {
            delay(350)
            bootProgress = 0.42f
            bootStageText = "ПРОВЕРКА КРИПТОГРАФИИ X25519 + AES-256-GCM..."
            delay(550)
            bootProgress = 0.78f
            bootStageText = "ГОТОВНОСТЬ DUAL-TRANSPORT (UDP / TLS 1.3)..."
            delay(450)
            bootProgress = 1.0f
            bootStageText = "ЗАЩИЩЁННАЯ СРЕДА АКТИВНА"
        }

        val animatedProgress by animateFloatAsState(
            targetValue = bootProgress,
            animationSpec = tween(420, easing = FastOutSlowInEasing),
            label = "prog"
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF040710), Color(0xFF071126), Color(0xFF050811))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            // Subtle background constellation / cyber grid particles
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(CyberCyan.copy(alpha = 0.14f), Color.Transparent),
                        center = Offset(w * 0.5f, h * 0.42f),
                        radius = size.minDimension * 0.62f
                    ),
                    radius = size.minDimension * 0.62f,
                    center = Offset(w * 0.5f, h * 0.42f)
                )

                val step = 44.dp.toPx()
                var y = step
                while (y < h) {
                    drawLine(
                        color = Color(0x0B38BDF8),
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1f
                    )
                    y += step
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 32.dp)
            ) {
                // Animated Cyber Shield Emblem with Dual Orbital Rings
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(196.dp)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val c = Offset(size.width / 2f, size.height / 2f)
                        val outerR = size.minDimension * 0.45f
                        val innerR = size.minDimension * 0.36f

                        // Outer clockwise neon ring
                        rotate(ringSpin, pivot = c) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    0.0f to Color.Transparent,
                                    0.5f to CyberCyan.copy(alpha = 0.35f),
                                    0.88f to CyberCyan,
                                    1.0f to Color.Transparent,
                                    center = c
                                ),
                                radius = outerR,
                                center = c,
                                style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }

                        // Inner counter-clockwise emerald ring
                        rotate(counterSpin, pivot = c) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    0.0f to Color.Transparent,
                                    0.6f to CyberEmerald.copy(alpha = 0.3f),
                                    0.92f to CyberEmeraldBright,
                                    1.0f to Color.Transparent,
                                    center = c
                                ),
                                radius = innerR,
                                center = c,
                                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                            )
                        }
                    }

                    // Pulsing Vector Neon Shield + Astra Lightning Bolt
                    Canvas(
                        modifier = Modifier
                            .size(104.dp)
                            .scale(pulse)
                    ) {
                        val w = size.width
                        val h = size.height

                        val shield = Path().apply {
                            moveTo(w * 0.50f, h * 0.08f)
                            lineTo(w * 0.88f, h * 0.24f)
                            lineTo(w * 0.88f, h * 0.53f)
                            cubicTo(w * 0.88f, h * 0.76f, w * 0.71f, h * 0.89f, w * 0.50f, h * 0.95f)
                            cubicTo(w * 0.29f, h * 0.89f, w * 0.12f, h * 0.76f, w * 0.12f, h * 0.53f)
                            lineTo(w * 0.12f, h * 0.24f)
                            close()
                        }

                        drawPath(
                            path = shield,
                            brush = Brush.linearGradient(
                                listOf(CyberCyan.copy(alpha = 0.22f), CyberEmerald.copy(alpha = 0.22f))
                            )
                        )
                        drawPath(
                            path = shield,
                            brush = Brush.linearGradient(
                                listOf(CyberCyan, CyberBlue, CyberEmeraldBright)
                            ),
                            style = Stroke(width = 3.2.dp.toPx(), join = StrokeJoin.Round)
                        )

                        val bolt = Path().apply {
                            moveTo(w * 0.55f, h * 0.25f)
                            lineTo(w * 0.34f, h * 0.55f)
                            lineTo(w * 0.49f, h * 0.55f)
                            lineTo(w * 0.45f, h * 0.79f)
                            lineTo(w * 0.67f, h * 0.49f)
                            lineTo(w * 0.52f, h * 0.49f)
                            close()
                        }
                        drawPath(
                            path = bolt,
                            brush = Brush.verticalGradient(
                                listOf(Color.White, CyberCyan, CyberEmeraldBright)
                            )
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "ASTRA VPN",
                    color = Color.White,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 4.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (com.astravpn.client.BuildConfig.IS_COMMERCIAL)
                        "ЗАЩИЩЁННЫЙ ИНТЕРНЕТ"
                    else "NEXT-GEN STEALTH TUNNEL",
                    color = CyberCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.4.sp
                )

                Spacer(modifier = Modifier.height(42.dp))

                // Neon Progress Bar
                Box(
                    modifier = Modifier
                        .width(230.dp)
                        .height(5.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0xFF111C35))
                        .border(0.5.dp, Color(0x3338BDF8), RoundedCornerShape(99.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(animatedProgress)
                            .clip(RoundedCornerShape(99.dp))
                            .background(
                                Brush.horizontalGradient(listOf(CyberBlue, CyberCyan, CyberEmeraldBright))
                            )
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = bootStageText,
                    color = CyberTextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
