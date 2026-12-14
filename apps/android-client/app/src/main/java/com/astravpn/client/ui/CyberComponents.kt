package com.astravpn.client.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astravpn.client.BuildConfig
import com.astravpn.client.data.SubscriptionExpiry
import com.astravpn.client.data.SubscriptionManifest
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// ---------------------------------------------------------------------------
// High-contrast OLED palette: opaque panels keep menu text clear over the backdrop
// ---------------------------------------------------------------------------
val CyberBgTop = Color(0xFF050811)
val CyberBgBottom = Color(0xFF081226)
val CyberPanelSurface = Color(0xFF0D1728)
val CyberPanelBorder = Color(0xFF26364E)
val CyberCyan = Color(0xFF22D3EE)
val CyberBlue = Color(0xFF3B82F6)
val CyberEmerald = Color(0xFF10B981)
val CyberEmeraldBright = Color(0xFF34D399)
val CyberTextMuted = Color(0xFF94A3B8)
// Keep tertiary copy readable on the OLED surfaces (roughly 5.5:1 contrast on cards).
val CyberTextDim = Color(0xFF7F91A7)
val CyberSurfaceRaised = Color(0xFF16233E)
val CyberSurfaceSunken = Color(0xFF0B1425)
val CyberAmber = Color(0xFFFBBF24)
val CyberRed = Color(0xFFF87171)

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

/** Human "1 ч 12 мин" label used by the session summary card. */
fun formatDurationCompact(sec: Long): String {
    if (sec <= 0L) return "0 мин"
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return when {
        h > 0 -> "$h ч $m мин"
        m > 0 -> "$m мин $s с"
        else -> "$s с"
    }
}

// ---------------------------------------------------------------------------
// Interaction: press-to-scale + haptic tick (gives every control physical weight)
// ---------------------------------------------------------------------------
@Composable
fun Modifier.pressable(
    haptic: Boolean = true,
    scaleDown: Float = 0.96f,
    enabled: Boolean = true,
    accessibilityLabel: String? = null,
    accessibilityStateDescription: String? = null,
    onClick: () -> Unit
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) scaleDown else 1f,
        animationSpec = spring(dampingRatio = 0.42f, stiffness = 1100f),
        label = "pressScale"
    )
    val haptics = LocalHapticFeedback.current
    val interactiveModifier = this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = interaction,
            indication = null,
            enabled = enabled,
            onClick = {
                if (haptic) {
                    runCatching { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                }
                onClick()
            }
        )

    if (accessibilityLabel == null && accessibilityStateDescription == null) {
        return interactiveModifier
    }
    return interactiveModifier.semantics {
        accessibilityLabel?.let { contentDescription = it }
        accessibilityStateDescription?.let { stateDescription = it }
        role = Role.Button
    }
}

// ---------------------------------------------------------------------------
// Opaque panel: no translucency or specular overlay behind menu text
// ---------------------------------------------------------------------------
@Composable
fun PanelCard(
    modifier: Modifier = Modifier,
    highlightBorder: Color = CyberPanelBorder,
    cornerRadius: Dp = 18.dp,
    contentPadding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    Column(
        modifier = modifier
            .clip(shape)
            .background(CyberPanelSurface)
            .border(width = 1.dp, color = highlightBorder, shape = shape)
            .padding(contentPadding),
        content = content
    )
}

/** Small uppercase caption used above grouped content. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        color = CyberTextDim,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.4.sp,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
    )
}

/** Pill that shows tunnel state: emerald when protected, amber when connecting, grey when off. */
@Composable
fun StatusPill(
    isConnected: Boolean,
    isConnecting: Boolean,
    isError: Boolean = false,
    // Seconds since the last packet from the server (-1 = unknown). A tunnel whose server has
    // gone quiet is not "protected", even though the socket and the timer are still alive.
    serverSilenceSec: Long = -1L,
    modifier: Modifier = Modifier
) {
    val stale = isConnected && serverSilenceSec >= 25L
    val accent = when {
        isError -> CyberRed
        stale -> CyberAmber
        isConnected -> CyberEmeraldBright
        isConnecting -> CyberAmber
        else -> CyberTextMuted
    }
    val label = when {
        isError -> "ОШИБКА"
        stale -> "НЕТ ОТВЕТА ${serverSilenceSec}с"
        isConnected -> "ПОДКЛЮЧЕНО"
        isConnecting -> "ПОДКЛЮЧЕНИЕ"
        else -> "ЗАЩИТА ВЫКЛЮЧЕНА"
    }
    val pulsing = rememberInfiniteTransition(label = "statusPill")
    val dotAlpha by pulsing.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse),
        label = "statusDot"
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(99.dp))
            .background(accent.copy(alpha = 0.12f))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(99.dp))
            .padding(horizontal = 11.dp, vertical = 5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = if (isConnecting) dotAlpha else 1f))
        )
        Spacer(modifier = Modifier.width(7.dp))
        Text(
            text = label,
            color = accent,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.1.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Plan badge next to the app name: TRIAL / PRO / MAX / MANUAL.
 * Colour carries the meaning — amber needs action, violet is paid, cyan is the owner's own key.
 */
@Composable
fun PlanBadge(
    planName: String,
    isTrial: Boolean,
    isExpired: Boolean = false,
    modifier: Modifier = Modifier
) {
    val label = planBadgeLabel(planName, isTrial)
    val accent = when {
        isExpired -> CyberRed
        isTrial -> CyberAmber
        label == "MAX" -> Color(0xFFA78BFA)
        label == "MANUAL" -> CyberCyan
        else -> CyberEmeraldBright
    }
    if (label.isBlank()) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(accent.copy(alpha = 0.15f))
            .border(1.dp, accent.copy(alpha = 0.42f), RoundedCornerShape(7.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 9.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.8.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}

/** Maps a server plan ("Astra Pro — 1 месяц") to the short badge the header shows. */
fun planBadgeLabel(planName: String, isTrial: Boolean): String {
    if (isTrial) return "TRIAL"
    val n = planName.lowercase()
    return when {
        n.isBlank() -> ""
        n.contains("max") -> "MAX"
        n.contains("pro") -> "PRO"
        else -> "MANUAL"
    }
}

/**
 * "Осталось 8.4 ГБ до 12 января" — the monthly quota block.
 * Unlimited plans get a calm "Без лимита" instead of an empty bar.
 */
@Composable
fun TrafficQuotaCard(
    usedBytes: Long,
    limitBytes: Long,
    resetAtIso: String,
    isTrial: Boolean,
    modifier: Modifier = Modifier,
    onUpgrade: (() -> Unit)? = null
) {
    val unlimited = limitBytes <= 0L
    val remaining = if (unlimited) 0L else (limitBytes - usedBytes).coerceAtLeast(0L)
    val usedFraction = if (unlimited || limitBytes <= 0L) 0f
    else (usedBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
    val nearlyOut = !unlimited && usedFraction >= 0.85f
    val accent = when {
        unlimited -> CyberCyan
        nearlyOut -> CyberRed
        usedFraction >= 0.65f -> CyberAmber
        else -> CyberEmeraldBright
    }
    val animatedFraction by animateFloatAsState(
        targetValue = usedFraction,
        animationSpec = tween(700, easing = FastOutSlowInEasing),
        label = "quotaBar"
    )

    PanelCard(
        modifier = modifier,
        highlightBorder = accent.copy(alpha = 0.30f),
        contentPadding = 13.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isTrial) "ПРОБНЫЙ ПЕРИОД" else "ТРАФИК В ЭТОМ МЕСЯЦЕ",
                color = CyberTextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                maxLines = 1,
                softWrap = false
            )
            if (!unlimited) {
                Text(
                    text = "${(usedFraction * 100).toInt()}%",
                    color = accent,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
        Spacer(modifier = Modifier.height(7.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = if (unlimited) "Без лимита" else formatBytesCompact(remaining),
                color = Color.White,
                fontSize = 21.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false
            )
            if (!unlimited) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "осталось из ${formatBytesCompact(limitBytes)}",
                    color = CyberTextDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(bottom = 3.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(Color(0x1FFFFFFF))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(if (unlimited) 1f else animatedFraction)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(99.dp))
                    .background(
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.75f), accent)
                        )
                    )
            )
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = buildString {
                if (!unlimited) {
                    append("Израсходовано ${formatBytesCompact(usedBytes)}")
                } else {
                    append("Скорость не ограничена")
                }
                val resetLabel = com.astravpn.client.data.SubscriptionExpiry.humanDate(resetAtIso)
                if (resetLabel.isNotBlank()) append(" · сброс $resetLabel")
            },
            color = CyberTextDim,
            fontSize = 10.sp,
            maxLines = 1,
            softWrap = false
        )
        val upgradeAction = onUpgrade
        if (nearlyOut && upgradeAction != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = upgradeAction,
                colors = ButtonDefaults.buttonColors(containerColor = accent),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Заканчивается — продлить",
                    color = Color(0xFF041019),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/** Compact pill action used by the quick-actions row. */
@Composable
fun QuickActionChip(
    icon: AstraIconKind,
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = CyberCyan,
    enabled: Boolean = true,
    loading: Boolean = false,
    accessibilityLabel: String = label,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(Brush.verticalGradient(listOf(CyberSurfaceRaised, CyberSurfaceSunken)))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(15.dp))
            .pressable(
                enabled = enabled && !loading,
                scaleDown = 0.93f,
                accessibilityLabel = accessibilityLabel,
                accessibilityStateDescription = if (loading) "Выполняется загрузка" else null,
                onClick = onClick
            )
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        if (loading) {
            // A dimmed chip reads as "broken"; a spinner reads as "working".
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                color = accent,
                strokeWidth = 1.6.dp
            )
        } else {
            AstraIcon(kind = icon, iconSize = 14.dp, tint = if (enabled) accent else CyberTextDim)
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            color = if (enabled) Color.White else CyberTextDim,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Speed card: icon + big monospace value + smooth sparkline + peak. Two of these sit side by side,
 * exactly like the reference concept (download left, upload right).
 */
@Composable
fun SpeedTile(
    label: String,
    speedLabel: String,
    peakLabel: String,
    accent: Color,
    icon: AstraIconKind,
    samples: List<Long>,
    modifier: Modifier = Modifier
) {
    PanelCard(
        modifier = modifier,
        highlightBorder = accent.copy(alpha = 0.30f),
        contentPadding = 13.dp
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f))
                    .border(1.dp, accent.copy(alpha = 0.35f), CircleShape)
            ) {
                AstraIcon(kind = icon, iconSize = 13.dp, tint = accent)
            }
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = label.uppercase(),
                color = CyberTextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = speedLabel,
            color = Color.White,
            fontSize = 19.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false
        )
        Spacer(modifier = Modifier.height(5.dp))
        TrafficSparkline(
            samples = samples,
            color = accent,
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = peakLabel,
            color = CyberTextDim,
            fontSize = 9.5.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}

/** Totals for the current connection — a new "what did this session do for me" block. */
@Composable
fun SessionSummaryCard(
    uptimeSec: Long,
    rxBytes: Long,
    txBytes: Long,
    modifier: Modifier = Modifier
) {
    PanelCard(modifier = modifier, contentPadding = 14.dp) {
        SectionLabel("За эту сессию")
        Spacer(modifier = Modifier.height(9.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SessionMetric(
                caption = "Время",
                value = formatDurationCompact(uptimeSec),
                accent = CyberCyan,
                modifier = Modifier.weight(1f)
            )
            SessionMetric(
                caption = "Принято",
                value = formatBytesCompact(rxBytes),
                accent = CyberEmeraldBright,
                modifier = Modifier.weight(1f)
            )
            SessionMetric(
                caption = "Отдано",
                value = formatBytesCompact(txBytes),
                accent = CyberBlue,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SessionMetric(caption: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            color = accent,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = caption,
            color = CyberTextDim,
            fontSize = 9.5.sp,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center
        )
    }
}

// ---------------------------------------------------------------------------
// Brand mark: glass shield + power glyph (same silhouette as the launcher icon)
// ---------------------------------------------------------------------------
@Composable
fun AstraShieldMark(
    modifier: Modifier = Modifier,
    glow: Color = CyberCyan,
    core: Color = CyberEmeraldBright
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glow.copy(alpha = 0.30f), Color.Transparent),
                center = Offset(w * 0.5f, h * 0.45f),
                radius = w * 0.78f
            ),
            radius = w * 0.78f,
            center = Offset(w * 0.5f, h * 0.45f)
        )

        val shield = Path().apply {
            moveTo(w * 0.50f, h * 0.05f)
            lineTo(w * 0.90f, h * 0.22f)
            lineTo(w * 0.90f, h * 0.50f)
            cubicTo(w * 0.90f, h * 0.74f, w * 0.72f, h * 0.88f, w * 0.50f, h * 0.96f)
            cubicTo(w * 0.28f, h * 0.88f, w * 0.10f, h * 0.74f, w * 0.10f, h * 0.50f)
            lineTo(w * 0.10f, h * 0.22f)
            close()
        }

        drawPath(
            path = shield,
            brush = Brush.linearGradient(
                colors = listOf(glow.copy(alpha = 0.95f), core.copy(alpha = 0.95f)),
                start = Offset(w * 0.15f, 0f),
                end = Offset(w * 0.85f, h)
            )
        )
        drawPath(
            path = shield,
            color = Color.White.copy(alpha = 0.45f),
            style = Stroke(width = min(w, h) * 0.035f, join = StrokeJoin.Round)
        )

        // Power glyph
        val cx = w * 0.50f
        val cy = h * 0.55f
        val r = min(w, h) * 0.185f
        val stroke = min(w, h) * 0.085f
        drawArc(
            color = Color.White,
            startAngle = -56f,
            sweepAngle = 292f,
            useCenter = false,
            topLeft = Offset(cx - r, cy - r),
            size = Size(r * 2f, r * 2f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        drawLine(
            color = Color.White,
            start = Offset(cx, cy - r * 1.42f),
            end = Offset(cx, cy - r * 0.10f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

// ---------------------------------------------------------------------------
// The power orb: layered glass sphere with real depth, press feedback and radar
// ---------------------------------------------------------------------------
// The visual die is ~10% larger than the original 70% scale on full-height screens.
// Its 250 dp parent remains the unchanged, generous touch target; compact screens scale only
// the artwork down enough to preserve room for the dashboard controls.
private const val PRO_DIE_VISUAL_SCALE = 0.77f
private val ProIdleAccent = Color(0xFF79B8C8)
private val ProConnectedAccent = Color(0xFF48F276)
private val ProTransitionAccent = Color(0xFFF4C97B)
private val ProErrorAccent = Color(0xFFFCA5A5)

@Composable
fun CyberPowerOrb(
    isConnected: Boolean,
    isConnecting: Boolean,
    transportLabel: String,
    isStale: Boolean = false,
    isError: Boolean = false,
    diceAnimationEnabled: Boolean = true,
    onClick: () -> Unit
) {
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val adaptiveDieVisualScale =
        PRO_DIE_VISUAL_SCALE * (screenHeightDp / 720f).coerceIn(0.91f, 1f)
    val accessibleState = when {
        isError -> "Ошибка подключения"
        isStale -> "Подключён, но сервер не отвечает"
        isConnecting -> "Выполняется подключение"
        isConnected -> "VPN подключён"
        else -> "VPN выключен"
    }
    val accessibleAction = when {
        isConnected || isStale -> "Отключить VPN"
        isConnecting -> "Отменить подключение VPN"
        else -> "Подключить VPN"
    }
    val infinite = rememberInfiniteTransition(label = "orb")

    val radarWave1 by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave1"
    )
    val radarWave2 by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, delayMillis = 1300, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave2"
    )
    val sweepAngle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 1400 else 6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweep"
    )
    val breathe by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(3200, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathe"
    )

    // A single timeline drives all three axes so the die tumbles as one smooth object.
    // The selected pose is decorative; the VPN callback still runs immediately on tap.
    val diceRollProgress = remember { Animatable(1f) }
    val diceFrom = remember { mutableStateOf(DiceOrientation(0f, 0f, 0f)) }
    val diceTo = remember { mutableStateOf(DiceOrientation(0f, 0f, 0f)) }
    val diceRollScope = rememberCoroutineScope()
    val random = remember { Random.Default }

    // Read progress in composition so every animation frame invalidates the die's Canvas.
    val currentDiceProgress = diceRollProgress.value
    LaunchedEffect(diceAnimationEnabled) {
        if (!diceAnimationEnabled) {
            val settledPose = interpolateDiceOrientation(
                diceFrom.value,
                diceTo.value,
                diceRollProgress.value
            )
            diceFrom.value = settledPose
            diceTo.value = settledPose
            diceRollProgress.snapTo(1f)
        }
    }

    // Pro uses three visibly distinct lighting states: calm blue while off, green while
    // protected, and a soft amber while connecting or when the tunnel has gone quiet.
    val primaryGlow = when {
        BuildConfig.IS_COMMERCIAL && isError -> ProErrorAccent
        BuildConfig.IS_COMMERCIAL && (isConnecting || isStale) -> ProTransitionAccent
        BuildConfig.IS_COMMERCIAL && isConnected -> ProConnectedAccent
        BuildConfig.IS_COMMERCIAL -> ProIdleAccent
        isError -> CyberRed
        isConnecting || isStale -> CyberAmber
        isConnected -> CyberEmeraldBright
        else -> CyberCyan
    }
    val secondaryGlow = when {
        BuildConfig.IS_COMMERCIAL && isError -> Color(0xFFB45F69)
        BuildConfig.IS_COMMERCIAL && (isConnecting || isStale) -> Color(0xFFC08C45)
        BuildConfig.IS_COMMERCIAL && isConnected -> Color(0xFF4389EC)
        isError -> Color(0xFFB91C1C)
        isConnecting || isStale -> Color(0xFFD97706)
        isConnected -> CyberEmerald
        else -> CyberBlue
    }
    val sphereSpot = when {
        isError -> Color(0xFFFFD7D7)
        isConnecting || isStale -> Color(0xFFFFE2A3)
        isConnected -> Color(0xFFB9F6DA)
        else -> Color(0xFFB6F1FB)
    }
    val sphereMid = when {
        isError -> Color(0xFFDC2626)
        isConnecting || isStale -> Color(0xFFD97706)
        isConnected -> Color(0xFF10B981)
        else -> Color(0xFF06B6D4)
    }
    val sphereDeep = when {
        isError -> Color(0xFF7F1D1D)
        isConnecting || isStale -> Color(0xFF92400E)
        isConnected -> Color(0xFF047857)
        else -> Color(0xFF0E7490)
    }
    val sphereEdge = when {
        isError -> Color(0xFF450A0A)
        isConnecting || isStale -> Color(0xFF451A03)
        isConnected -> Color(0xFF022C22)
        else -> Color(0xFF062A3E)
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(250.dp)
            .pressable(
                scaleDown = 0.93f,
                accessibilityLabel = accessibleAction,
                accessibilityStateDescription = accessibleState
            ) {
                if (BuildConfig.IS_COMMERCIAL && diceAnimationEnabled) {
                    val currentPose = interpolateDiceOrientation(
                        diceFrom.value,
                        diceTo.value,
                        currentDiceProgress
                    )
                    val targetPose = diceOrientationForFace(random.nextInt(1, 7))
                    val finalPose = DiceOrientation(
                        x = nextDiceAngle(targetPose.x, currentPose.x, 1 + random.nextInt(2)),
                        y = nextDiceAngle(targetPose.y, currentPose.y, 1 + random.nextInt(2)),
                        z = nextDiceAngle(targetPose.z, currentPose.z, 1 + random.nextInt(2))
                    )
                    diceRollScope.launch {
                        // Reset first, then publish the new start/end together to avoid a
                        // one-frame flash of the destination when a roll is interrupted.
                        diceRollProgress.snapTo(0f)
                        diceFrom.value = currentPose
                        diceTo.value = finalPose
                        diceRollProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(
                                durationMillis = 1_500 + random.nextInt(251),
                                easing = CubicBezierEasing(0.16f, 0.68f, 0.28f, 1f)
                            )
                        )
                    }
                }
                onClick()
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // The Pro control is the die itself. Do not draw the old circular HUD
            // underneath its translucent glass faces; that orb was visible through it.
            if (BuildConfig.IS_COMMERCIAL) return@Canvas

            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = size.minDimension * 0.30f

            // Ambient halo grows while connected
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryGlow.copy(alpha = (if (isConnected) 0.30f else 0.16f) + 0.06f * breathe),
                        Color.Transparent
                    ),
                    center = center,
                    radius = size.minDimension * 0.52f
                ),
                radius = size.minDimension * 0.52f,
                center = center
            )

            // Expanding radar waves
            if (isConnected || isConnecting) {
                listOf(radarWave1, radarWave2).forEach { progress ->
                    val r = baseRadius + (size.minDimension * 0.19f) * progress
                    drawCircle(
                        color = primaryGlow.copy(alpha = (1f - progress) * 0.40f),
                        radius = r,
                        center = center,
                        style = Stroke(width = 1.6.dp.toPx())
                    )
                }
            }

            // Static guide ring with tick marks
            drawCircle(
                color = Color.White.copy(alpha = 0.06f),
                radius = baseRadius + 14.dp.toPx(),
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )
            for (i in 0 until 60) {
                val angle = Math.toRadians((i * 6).toDouble())
                val isMajor = i % 5 == 0
                val inner = baseRadius + 14.dp.toPx() + 3.dp.toPx()
                val outer = inner + (if (isMajor) 4.dp.toPx() else 2.dp.toPx())
                val start = Offset(
                    center.x + (inner * kotlin.math.cos(angle)).toFloat(),
                    center.y + (inner * sin(angle)).toFloat()
                )
                val end = Offset(
                    center.x + (outer * kotlin.math.cos(angle)).toFloat(),
                    center.y + (outer * sin(angle)).toFloat()
                )
                drawLine(
                    color = primaryGlow.copy(alpha = if (isMajor) 0.22f else 0.09f),
                    start = start,
                    end = end,
                    strokeWidth = 1.dp.toPx()
                )
            }

            // Rotating orbital arc
            rotate(degrees = sweepAngle, pivot = center) {
                drawCircle(
                    brush = Brush.sweepGradient(
                        0.0f to Color.Transparent,
                        0.55f to secondaryGlow.copy(alpha = 0.20f),
                        0.86f to primaryGlow.copy(alpha = 0.95f),
                        1.0f to Color.Transparent,
                        center = center
                    ),
                    radius = baseRadius + 10.dp.toPx(),
                    center = center,
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        if (BuildConfig.IS_COMMERCIAL) {
            // A restrained halo makes the connection state visible on the die itself,
            // even though its numbered faces retain their own neon colors.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension * 0.48f
                val baseAlpha = when {
                    isError -> 0.16f
                    isConnecting || isStale -> 0.17f
                    isConnected -> 0.20f
                    else -> 0.08f
                }
                val pulseAlpha = if (isConnecting || isStale) 0.05f * breathe else 0.02f * breathe
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primaryGlow.copy(alpha = baseAlpha + pulseAlpha),
                            primaryGlow.copy(alpha = baseAlpha * 0.35f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = radius
                    ),
                    radius = radius,
                    center = center
                )
                drawCircle(
                    color = primaryGlow.copy(
                        alpha = when {
                            isError -> 0.24f
                            isConnecting || isStale -> 0.28f + 0.04f * breathe
                            isConnected -> 0.30f
                            else -> 0.12f
                        }
                    ),
                    radius = size.minDimension * 0.40f,
                    center = center,
                    style = Stroke(width = 1.8.dp.toPx())
                )
            }
            // The 250 dp interaction area is unchanged. Only this art layer scales with
            // device height: max +10% on roomy screens, reverting near the old size on compact ones.
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = adaptiveDieVisualScale,
                        scaleY = adaptiveDieVisualScale
                    )
            ) {
                val pose = interpolateDiceOrientation(
                    diceFrom.value,
                    diceTo.value,
                    currentDiceProgress
                )
                drawCyberDice(
                    rotationX = pose.x,
                    rotationY = pose.y,
                    rotationZ = pose.z,
                    accent = primaryGlow,
                    isConnected = isConnected,
                    isConnectingOrStale = isConnecting || isStale,
                    isError = isError
                )
            }

        } else {
            // Lab/test edition keeps the original glass power orb and layout.
            // Sphere body: shadow → radial volume → bottom occlusion → specular → rim light
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(150.dp)
                    .shadow(
                        elevation = 26.dp,
                        shape = CircleShape,
                        clip = false,
                        ambientColor = sphereMid.copy(alpha = 0.85f),
                        spotColor = sphereMid
                    )
                    .clip(CircleShape)
                    .background(sphereDeep)
                    .drawWithContent {
                        val w = size.width
                        val h = size.height
                        val center = Offset(w / 2f, h / 2f)
                        val radius = w / 2f

                        // Volumetric base — light source upper-left
                        drawCircle(
                            brush = Brush.radialGradient(
                                0.00f to sphereSpot,
                                0.30f to sphereMid,
                                0.72f to sphereDeep,
                                1.00f to sphereEdge,
                                center = Offset(w * 0.34f, h * 0.24f),
                                radius = w * 1.05f
                            ),
                            radius = radius,
                            center = center
                        )

                        // Occlusion at the bottom edge (sells the sphere)
                        drawCircle(
                            brush = Brush.radialGradient(
                                0.00f to Color.Transparent,
                                0.62f to Color.Transparent,
                                1.00f to Color.Black.copy(alpha = 0.45f),
                                center = Offset(w * 0.42f, h * 0.30f),
                                radius = w * 0.98f
                            ),
                            radius = radius,
                            center = center
                        )

                        // Specular highlight
                        drawOval(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.50f + 0.06f * breathe),
                                    Color.White.copy(alpha = 0.10f),
                                    Color.Transparent
                                ),
                                center = Offset(w * 0.34f, h * 0.20f),
                                radius = w * 0.30f
                            ),
                            topLeft = Offset(w * 0.10f, h * 0.02f),
                            size = Size(w * 0.52f, h * 0.34f)
                        )

                        // Inner rim light
                        drawCircle(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.55f),
                                    Color.Transparent,
                                    primaryGlow.copy(alpha = 0.55f)
                                )
                            ),
                            radius = radius - 1.dp.toPx(),
                            center = center,
                            style = Stroke(width = 1.6.dp.toPx())
                        )

                        drawContent()
                    }
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // Keep the Lab/test edition's existing power glyph unchanged.
                    Canvas(modifier = Modifier.size(38.dp)) {
                        val stroke = 3.4.dp.toPx()
                        val r = size.minDimension * 0.36f
                        val c = Offset(size.width / 2f, size.height / 2f + 2.dp.toPx())
                        drawArc(
                            color = Color.Black.copy(alpha = 0.22f),
                            startAngle = -55f,
                            sweepAngle = 290f,
                            useCenter = false,
                            topLeft = Offset(c.x - r, c.y - r + 1.5.dp.toPx()),
                            size = Size(r * 2f, r * 2f),
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                        drawArc(
                            color = Color.White,
                            startAngle = -55f,
                            sweepAngle = 290f,
                            useCenter = false,
                            topLeft = Offset(c.x - r, c.y - r),
                            size = Size(r * 2f, r * 2f),
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                        drawLine(
                            color = Color.Black.copy(alpha = 0.22f),
                            start = Offset(c.x, c.y - r - 3.dp.toPx() + 1.5.dp.toPx()),
                            end = Offset(c.x, c.y - 1.dp.toPx() + 1.5.dp.toPx()),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round
                        )
                        drawLine(
                            color = Color.White,
                            start = Offset(c.x, c.y - r - 3.dp.toPx()),
                            end = Offset(c.x, c.y - 1.dp.toPx()),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round
                        )
                    }
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(
                        text = when {
                            isError -> "ОШИБКА"
                            isStale -> "НЕТ ОТВЕТА"
                            isConnecting -> "ПОДКЛЮЧЕНИЕ…"
                            isConnected -> "ПОДКЛЮЧЕНО"
                            else -> "ПУСК"
                        },
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.4.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = transportLabel,
                        color = Color.White.copy(alpha = 0.80f),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
fun ProConnectionStatus(
    isConnected: Boolean,
    isConnecting: Boolean,
    isStale: Boolean,
    transportLabel: String,
    isError: Boolean = false
) {
    val showConnectedConfirmation = remember { mutableStateOf(false) }
    LaunchedEffect(isConnected) {
        showConnectedConfirmation.value = isConnected
        if (isConnected) {
            delay(3_000L)
            showConnectedConfirmation.value = false
        }
    }

    val accent = when {
        isError -> ProErrorAccent
        isStale || isConnecting -> ProTransitionAccent
        isConnected -> ProConnectedAccent
        else -> ProIdleAccent
    }
    AnimatedVisibility(
        visible = isError || isStale || isConnecting || showConnectedConfirmation.value,
        enter = fadeIn(animationSpec = tween(durationMillis = 150)),
        exit = fadeOut(animationSpec = tween(durationMillis = 180))
    ) {
        val statusShape = RoundedCornerShape(12.dp)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .padding(top = 8.dp)
                .clip(statusShape)
                .background(Color(0xDD071226))
                .border(1.dp, accent.copy(alpha = 0.48f), statusShape)
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                text = when {
                    isError -> "ОШИБКА"
                    isStale -> "НЕТ ОТВЕТА"
                    isConnecting -> "ПОДКЛЮЧЕНИЕ…"
                    else -> "ПОДКЛЮЧЕНО"
                },
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.8.sp,
                maxLines = 1,
                softWrap = false
            )
            if (!isStale) {
                Text(
                    text = transportLabel,
                    color = Color.White.copy(alpha = 0.88f),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.45.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Classic 3D die used by the connection orb. Opposite faces follow the standard
// 1–6 / 2–5 / 3–4 pairing; the pips are drawn on actual projected cube surfaces.
// ---------------------------------------------------------------------------
private data class DiceOrientation(val x: Float, val y: Float, val z: Float)

private fun diceOrientationForFace(face: Int): DiceOrientation = when (face) {
    2 -> DiceOrientation(x = 0f, y = -90f, z = 0f) // right face toward the camera
    3 -> DiceOrientation(x = 90f, y = 0f, z = 0f)  // top face toward the camera
    4 -> DiceOrientation(x = -90f, y = 0f, z = 0f) // bottom face toward the camera
    5 -> DiceOrientation(x = 0f, y = 90f, z = 0f) // left face toward the camera
    6 -> DiceOrientation(x = 180f, y = 0f, z = 0f) // back face toward the camera
    else -> DiceOrientation(x = 0f, y = 0f, z = 0f) // face one starts in front
}

private fun interpolateDiceOrientation(
    from: DiceOrientation,
    to: DiceOrientation,
    progress: Float
): DiceOrientation {
    val fraction = progress.coerceIn(0f, 1f)
    return DiceOrientation(
        x = from.x + (to.x - from.x) * fraction,
        y = from.y + (to.y - from.y) * fraction,
        z = from.z + (to.z - from.z) * fraction
    )
}

private fun nextDiceAngle(finalAngle: Float, currentAngle: Float, extraTurns: Int): Float {
    val firstEquivalentTurn = ceil((currentAngle - finalAngle) / 360f).toInt()
    return finalAngle + (firstEquivalentTurn + extraTurns) * 360f
}

private data class DiceVector3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: DiceVector3) = DiceVector3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: DiceVector3) = DiceVector3(x - other.x, y - other.y, z - other.z)
    operator fun times(scale: Float) = DiceVector3(x * scale, y * scale, z * scale)

    fun dot(other: DiceVector3): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: DiceVector3) = DiceVector3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )

    fun normalized(): DiceVector3 {
        val length = sqrt(x * x + y * y + z * z).coerceAtLeast(0.0001f)
        return this * (1f / length)
    }
}

private data class DiceFaceSurface(
    val value: Int,
    val normal: DiceVector3,
    val right: DiceVector3,
    val up: DiceVector3
)

private val classicDiceSurfaces = listOf(
    DiceFaceSurface(1, DiceVector3(0f, 0f, 1f), DiceVector3(1f, 0f, 0f), DiceVector3(0f, 1f, 0f)),
    DiceFaceSurface(2, DiceVector3(1f, 0f, 0f), DiceVector3(0f, 0f, -1f), DiceVector3(0f, 1f, 0f)),
    DiceFaceSurface(3, DiceVector3(0f, 1f, 0f), DiceVector3(1f, 0f, 0f), DiceVector3(0f, 0f, -1f)),
    DiceFaceSurface(4, DiceVector3(0f, -1f, 0f), DiceVector3(1f, 0f, 0f), DiceVector3(0f, 0f, 1f)),
    DiceFaceSurface(5, DiceVector3(-1f, 0f, 0f), DiceVector3(0f, 0f, 1f), DiceVector3(0f, 1f, 0f)),
    DiceFaceSurface(6, DiceVector3(0f, 0f, -1f), DiceVector3(-1f, 0f, 0f), DiceVector3(0f, 1f, 0f))
)

private data class DiceCamera(
    val position: DiceVector3,
    val forward: DiceVector3,
    val right: DiceVector3,
    val up: DiceVector3,
    val focalLength: Float
)

private data class ProjectedDicePoint(val position: Offset, val depth: Float)

private data class RenderedDiceFace(
    val surface: DiceFaceSurface,
    val normal: DiceVector3,
    val depth: Float,
    val outerPoints: List<Offset>,
    val innerPoints: List<Offset>
)

private class DiceRotation(rotationX: Float, rotationY: Float, rotationZ: Float) {
    private val cosX = cos(Math.toRadians(rotationX.toDouble())).toFloat()
    private val sinX = sin(Math.toRadians(rotationX.toDouble())).toFloat()
    private val cosY = cos(Math.toRadians(rotationY.toDouble())).toFloat()
    private val sinY = sin(Math.toRadians(rotationY.toDouble())).toFloat()
    private val cosZ = cos(Math.toRadians(rotationZ.toDouble())).toFloat()
    private val sinZ = sin(Math.toRadians(rotationZ.toDouble())).toFloat()

    fun apply(vector: DiceVector3): DiceVector3 {
        val xAfterZ = vector.x * cosZ - vector.y * sinZ
        val yAfterZ = vector.x * sinZ + vector.y * cosZ
        val yAfterX = yAfterZ * cosX - vector.z * sinX
        val zAfterX = yAfterZ * sinX + vector.z * cosX
        return DiceVector3(
            x = xAfterZ * cosY + zAfterX * sinY,
            y = yAfterX,
            z = -xAfterZ * sinY + zAfterX * cosY
        )
    }
}

private fun pointOnDiceFace(
    surface: DiceFaceSurface,
    x: Float,
    y: Float,
    normalOffset: Float
): DiceVector3 = surface.normal * normalOffset + surface.right * x + surface.up * y

private fun projectDicePoint(
    point: DiceVector3,
    camera: DiceCamera,
    screenCenter: Offset,
    modelScale: Float
): ProjectedDicePoint {
    val fromCamera = point - camera.position
    val depth = fromCamera.dot(camera.forward).coerceAtLeast(0.05f)
    val perspectiveScale = modelScale * camera.focalLength / depth
    return ProjectedDicePoint(
        position = Offset(
            x = screenCenter.x + fromCamera.dot(camera.right) * perspectiveScale,
            y = screenCenter.y - fromCamera.dot(camera.up) * perspectiveScale
        ),
        depth = depth
    )
}

private fun dicePolygon(points: List<Offset>, cornerRadius: Float = 0f): Path = Path().apply {
    if (points.isEmpty()) return@apply
    if (cornerRadius <= 0f || points.size < 3) {
        moveTo(points.first().x, points.first().y)
        for (index in 1 until points.size) lineTo(points[index].x, points[index].y)
        close()
        return@apply
    }

    val starts = ArrayList<Offset>(points.size)
    val ends = ArrayList<Offset>(points.size)
    points.indices.forEach { index ->
        val current = points[index]
        val previous = points[(index - 1 + points.size) % points.size]
        val next = points[(index + 1) % points.size]
        val previousX = previous.x - current.x
        val previousY = previous.y - current.y
        val nextX = next.x - current.x
        val nextY = next.y - current.y
        val previousLength = sqrt(previousX * previousX + previousY * previousY).coerceAtLeast(0.001f)
        val nextLength = sqrt(nextX * nextX + nextY * nextY).coerceAtLeast(0.001f)
        val radius = min(cornerRadius, min(previousLength, nextLength) * 0.20f)
        starts += Offset(
            current.x + previousX / previousLength * radius,
            current.y + previousY / previousLength * radius
        )
        ends += Offset(
            current.x + nextX / nextLength * radius,
            current.y + nextY / nextLength * radius
        )
    }

    moveTo(starts.first().x, starts.first().y)
    points.indices.forEach { index ->
        val vertex = points[index]
        val roundedStart = starts[index]
        val roundedEnd = ends[index]
        val control1 = Offset(
            roundedStart.x + (vertex.x - roundedStart.x) * (2f / 3f),
            roundedStart.y + (vertex.y - roundedStart.y) * (2f / 3f)
        )
        val control2 = Offset(
            roundedEnd.x + (vertex.x - roundedEnd.x) * (2f / 3f),
            roundedEnd.y + (vertex.y - roundedEnd.y) * (2f / 3f)
        )
        cubicTo(
            control1.x, control1.y,
            control2.x, control2.y,
            roundedEnd.x, roundedEnd.y
        )
        val nextStart = starts[(index + 1) % points.size]
        lineTo(nextStart.x, nextStart.y)
    }
    close()
}

private fun dicePipPositions(value: Int): List<Pair<Float, Float>> {
    // Keep the canonical 1–6 layouts inset from rounded panel edges so every ring
    // remains fully visible on its own face instead of colliding with a cube seam.
    val offset = 0.24f
    // Keep the two rings on face 2 closer together while preserving the diagonal.
    val twoPipOffset = offset * 0.75f
    val upperLeft = -offset to offset
    val upperRight = offset to offset
    val lowerLeft = -offset to -offset
    val lowerRight = offset to -offset
    val center = 0f to 0f
    return when (value) {
        1 -> listOf(center)
        // Mirror the 2-pip diagonal so, on the visible adjacent faces, 2 and 3
        // read in different directions instead of forming parallel rows.
        2 -> listOf(twoPipOffset to twoPipOffset, -twoPipOffset to -twoPipOffset)
        3 -> listOf(upperLeft, center, lowerRight)
        4 -> listOf(upperLeft, upperRight, lowerLeft, lowerRight)
        5 -> listOf(upperLeft, upperRight, center, lowerLeft, lowerRight)
        else -> listOf(
            -offset to offset, -offset to 0f, -offset to -offset,
            offset to offset, offset to 0f, offset to -offset
        )
    }
}

private val diceNeonPalette = listOf(
    Color(0xFF54F2FF), // cyan
    Color(0xFFFF67D4), // magenta
    Color(0xFFB48AFF), // violet
    Color(0xFFFFC46B), // amber
    Color(0xFF61F1C5), // mint
    Color(0xFF719BFF)  // electric blue
)

private const val DICE_RING_SEGMENTS = 32
private const val DICE_PIP_RING_RADIUS = 0.084f
private val diceRingUnitPoints = List(DICE_RING_SEGMENTS) { index ->
    val angle = Math.PI * 2.0 * index / DICE_RING_SEGMENTS
    Offset(cos(angle).toFloat(), sin(angle).toFloat())
}

private fun mixDiceColor(start: Color, end: Color, fraction: Float): Color {
    val amount = fraction.coerceIn(0f, 1f)
    return Color(
        red = start.red + (end.red - start.red) * amount,
        green = start.green + (end.green - start.green) * amount,
        blue = start.blue + (end.blue - start.blue) * amount,
        alpha = start.alpha + (end.alpha - start.alpha) * amount
    )
}

private fun projectDiceFaceRing(
    surface: DiceFaceSurface,
    centerX: Float,
    centerY: Float,
    radius: Float,
    normalOffset: Float,
    rotation: DiceRotation,
    camera: DiceCamera,
    screenCenter: Offset,
    modelScale: Float
): Path {
    val path = Path()
    diceRingUnitPoints.forEachIndexed { index, unitPoint ->
        val localPoint = pointOnDiceFace(
            surface = surface,
            x = centerX + unitPoint.x * radius,
            y = centerY + unitPoint.y * radius,
            normalOffset = normalOffset
        )
        val projected = projectDicePoint(
            rotation.apply(localPoint),
            camera,
            screenCenter,
            modelScale
        ).position
        if (index == 0) {
            path.moveTo(projected.x, projected.y)
        } else {
            path.lineTo(projected.x, projected.y)
        }
    }
    path.close()
    return path
}

private fun DrawScope.drawCyberDice(
    rotationX: Float,
    rotationY: Float,
    rotationZ: Float,
    accent: Color,
    isConnected: Boolean,
    isConnectingOrStale: Boolean,
    isError: Boolean
) {
    if (size.width <= 0f || size.height <= 0f) return

    // A stronger three-quarter angle gives the die a clearly visible top and side,
    // matching the rounded glass-cube reference instead of reading as a flat panel.
    val cameraPosition = DiceVector3(1.8f, 1.8f, 3.0f)
    val forward = DiceVector3(-cameraPosition.x, -cameraPosition.y, -cameraPosition.z).normalized()
    val right = forward.cross(DiceVector3(0f, 1f, 0f)).normalized()
    val camera = DiceCamera(
        position = cameraPosition,
        forward = forward,
        right = right,
        up = right.cross(forward).normalized(),
        focalLength = 3.4f
    )
    val center = Offset(size.width / 2f, size.height / 2f)
    // Projection geometry is independent from the 250 dp hit target; the caller
    // applies its height-adaptive visual scale to the completed die.
    val modelScale = size.minDimension * 0.58f
    val rotation = DiceRotation(rotationX, rotationY, rotationZ)

    val faces = classicDiceSurfaces.mapNotNull { surface ->
        val worldNormal = rotation.apply(surface.normal)
        val worldCenter = rotation.apply(surface.normal * 0.5f)
        if (worldNormal.dot(cameraPosition - worldCenter) <= 0.01f) return@mapNotNull null

        fun projectLocal(x: Float, y: Float, normalOffset: Float): Offset {
            val local = pointOnDiceFace(surface, x, y, normalOffset)
            val world = rotation.apply(local)
            return projectDicePoint(world, camera, center, modelScale).position
        }

        val outerHalf = 0.5f
        val innerHalf = 0.445f
        val depth = projectDicePoint(worldCenter, camera, center, modelScale).depth
        RenderedDiceFace(
            surface = surface,
            normal = worldNormal,
            depth = depth,
            outerPoints = listOf(
                projectLocal(-outerHalf, -outerHalf, outerHalf),
                projectLocal(outerHalf, -outerHalf, outerHalf),
                projectLocal(outerHalf, outerHalf, outerHalf),
                projectLocal(-outerHalf, outerHalf, outerHalf)
            ),
            innerPoints = listOf(
                projectLocal(-innerHalf, -innerHalf, 0.503f),
                projectLocal(innerHalf, -innerHalf, 0.503f),
                projectLocal(innerHalf, innerHalf, 0.503f),
                projectLocal(-innerHalf, innerHalf, 0.503f)
            )
        )
    }.sortedByDescending { it.depth }

    val lightDirection = DiceVector3(-0.42f, 0.72f, 1f).normalized()
    val neonEdgeColors = diceNeonPalette

    faces.forEach { face ->
        val outerPath = dicePolygon(
            face.outerPoints,
            cornerRadius = size.minDimension * 0.055f
        )
        val innerPath = dicePolygon(
            face.innerPoints,
            cornerRadius = size.minDimension * 0.06f
        )
        val illumination = ((face.normal.dot(lightDirection) + 1f) / 2f).coerceIn(0f, 1f)
        // Keep each numbered face's neon identity while tinting its glass and edges
        // enough to reinforce the current VPN connection state.
        val faceHue = diceNeonPalette[(face.surface.value - 1) % diceNeonPalette.size]
        val stateTint = when {
            isError -> 0.26f
            isConnected -> 0.24f
            isConnectingOrStale -> 0.22f
            else -> 0.10f
        }
        val faceNeon = mixDiceColor(faceHue, accent, stateTint)
        val glassHighlight = Color(0xFF142341).copy(alpha = 0.24f + illumination * 0.08f)
        val glassMid = mixDiceColor(
            Color(0xFF08152D).copy(alpha = 0.28f),
            faceNeon.copy(alpha = 0.34f),
            0.28f + illumination * 0.12f
        )
        val glassShadow = Color(0xFF080E22).copy(alpha = 0.34f)
        val edgeAccentAmount = when {
            isError -> 0.42f
            isConnected -> 0.38f
            isConnectingOrStale -> 0.40f
            else -> 0.12f
        }
        val edgeBrush = Brush.linearGradient(
            colors = neonEdgeColors.map { mixDiceColor(it, faceNeon, edgeAccentAmount) },
            start = face.outerPoints[3],
            end = face.outerPoints[1]
        )

        // Smoked, translucent glass with rounded inset panels and an iridescent neon rim.
        drawPath(outerPath, color = Color(0xFF08152B).copy(alpha = 0.22f))
        drawPath(
            path = innerPath,
            brush = Brush.linearGradient(
                colors = listOf(faceNeon.copy(alpha = 0.20f), glassHighlight, glassMid, glassShadow),
                start = face.innerPoints[3],
                end = face.innerPoints[1]
            )
        )
        drawPath(
            path = outerPath,
            color = faceNeon.copy(alpha = 0.24f),
            style = Stroke(width = 6.dp.toPx(), join = StrokeJoin.Round)
        )
        drawPath(
            path = outerPath,
            brush = edgeBrush,
            style = Stroke(width = 1.8.dp.toPx(), join = StrokeJoin.Round)
        )
        drawPath(
            path = innerPath,
            color = Color.White.copy(alpha = 0.30f),
            style = Stroke(width = 0.9.dp.toPx(), join = StrokeJoin.Round)
        )
        drawLine(
            color = Color.White.copy(alpha = 0.44f),
            start = face.innerPoints[2],
            end = face.innerPoints[3],
            strokeWidth = 0.9.dp.toPx(),
            cap = StrokeCap.Round
        )
    }

    // Paint the complete dot patterns only after every glass face. Each ring's
    // contour is sampled in face-local coordinates and perspective-projected,
    // so its ellipse, tilt and foreshortening follow the surface beneath it.
    faces.forEach { face ->
        val innerPath = dicePolygon(
            face.innerPoints,
            cornerRadius = size.minDimension * 0.06f
        )
        clipPath(innerPath) {
            dicePipPositions(face.surface.value).forEachIndexed { pipIndex, (pipX, pipY) ->
                val paletteIndex = (face.surface.value - 1 + pipIndex) % diceNeonPalette.size
                val pipColor = mixDiceColor(
                    diceNeonPalette[paletteIndex],
                    accent,
                    when {
                        isError -> 0.14f
                        isConnected -> 0.13f
                        isConnectingOrStale -> 0.15f
                        else -> 0.07f
                    }
                )
                val ringPath = projectDiceFaceRing(
                    surface = face.surface,
                    centerX = pipX,
                    centerY = pipY,
                    radius = DICE_PIP_RING_RADIUS,
                    normalOffset = 0.508f,
                    rotation = rotation,
                    camera = camera,
                    screenCenter = center,
                    modelScale = modelScale
                )
                val innerRingPath = projectDiceFaceRing(
                    surface = face.surface,
                    centerX = pipX,
                    centerY = pipY,
                    radius = DICE_PIP_RING_RADIUS * 0.74f,
                    normalOffset = 0.508f,
                    rotation = rotation,
                    camera = camera,
                    screenCenter = center,
                    modelScale = modelScale
                )

                drawPath(
                    path = ringPath,
                    color = pipColor.copy(alpha = if (isConnected) 0.30f else 0.22f),
                    style = Stroke(
                        width = 5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
                drawPath(
                    path = ringPath,
                    color = pipColor.copy(alpha = 0.98f),
                    style = Stroke(
                        width = 1.45.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
                drawPath(
                    path = innerRingPath,
                    color = Color.White.copy(alpha = 0.68f),
                    style = Stroke(
                        width = 0.6.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Sparklines — smooth cubic curves with gradient fill and a glowing head dot
// ---------------------------------------------------------------------------
private fun buildSmoothLine(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points.first().x, points.first().y)
    for (i in 1 until points.size) {
        val prev = points[i - 1]
        val cur = points[i]
        val midX = (prev.x + cur.x) / 2f
        path.cubicTo(midX, prev.y, midX, cur.y, cur.x, cur.y)
    }
    return path
}

@Composable
fun TrafficSparkline(
    samples: List<Long>,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val series = if (samples.size < 2) List(2) { samples.firstOrNull() ?: 0L } else samples
        val peak = max(2048L, series.maxOrNull() ?: 0L).toFloat() * 1.25f
        val padY = 3.dp.toPx()

        val points = series.mapIndexed { idx, value ->
            Offset(
                x = w * idx / (series.size - 1).toFloat(),
                y = h - padY - (value / peak) * (h - padY * 2f)
            )
        }

        val line = buildSmoothLine(points)
        val fill = Path().apply {
            addPath(line)
            lineTo(points.last().x, h)
            lineTo(points.first().x, h)
            close()
        }
        drawPath(
            path = fill,
            brush = Brush.verticalGradient(
                colors = listOf(color.copy(alpha = 0.30f), Color.Transparent),
                startY = 0f,
                endY = h
            )
        )
        drawPath(
            path = line,
            color = color,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )

        val head = points.last()
        drawCircle(color = color.copy(alpha = 0.22f), radius = 6.dp.toPx(), center = head)
        drawCircle(color = Color.White, radius = 1.8.dp.toPx(), center = head)
    }
}

// ---------------------------------------------------------------------------
// Ambient background glows — cheap, static, gives the flat OLED backdrop depth
// ---------------------------------------------------------------------------
@Composable
fun CyberAmbientBackground(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val topGlow = Offset(size.width * 0.18f, size.height * 0.04f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(CyberCyan.copy(alpha = 0.15f), Color.Transparent),
                center = topGlow,
                radius = size.minDimension * 0.85f
            ),
            radius = size.minDimension * 0.85f,
            center = topGlow
        )
        val sideGlow = Offset(size.width * 0.95f, size.height * 0.40f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(CyberEmerald.copy(alpha = 0.11f), Color.Transparent),
                center = sideGlow,
                radius = size.minDimension * 0.70f
            ),
            radius = size.minDimension * 0.70f,
            center = sideGlow
        )
        val bottomGlow = Offset(size.width * 0.50f, size.height * 0.98f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(CyberBlue.copy(alpha = 0.10f), Color.Transparent),
                center = bottomGlow,
                radius = size.minDimension * 0.75f
            ),
            radius = size.minDimension * 0.75f,
            center = bottomGlow
        )
    }
}

/**
 * Always-visible subscription summary: plan, time left (with hours, not just days) and
 * monthly traffic. The dashboard used to hide the expiry behind an "expiring soon" branch,
 * so a user could not answer "how long do I still have?" without opening Profile.
 */
@Composable
fun SubscriptionOverviewCard(
    planName: String,
    isTrial: Boolean,
    expiresAtIso: String,
    usedBytes: Long,
    limitBytes: Long,
    resetAtIso: String,
    modifier: Modifier = Modifier,
    onRenew: () -> Unit = {}
) {
    val unlimited = limitBytes <= 0L
    val usedFraction = if (unlimited) 0f else (usedBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
    val expired = SubscriptionExpiry.isExpired(expiresAtIso)
    val hoursLeft = SubscriptionExpiry.hoursLeft(expiresAtIso)
    val expiringSoon = hoursLeft != null && hoursLeft in 0..72
    val trafficCritical = !unlimited && usedFraction >= 0.85f

    val timeAccent = when {
        expired -> CyberRed
        expiringSoon -> CyberAmber
        else -> CyberEmeraldBright
    }
    val trafficAccent = when {
        unlimited -> CyberCyan
        trafficCritical -> CyberRed
        usedFraction >= 0.65f -> CyberAmber
        else -> CyberEmeraldBright
    }
    val animatedFraction by animateFloatAsState(
        targetValue = usedFraction,
        animationSpec = tween(700, easing = FastOutSlowInEasing),
        label = "overviewTrafficBar"
    )

    PanelCard(
        modifier = modifier,
        highlightBorder = if (expired || trafficCritical) Color(0x66F87171) else Color(0x334CD9C0),
        contentPadding = 14.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "МОЯ ПОДПИСКА",
                color = CyberTextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                maxLines = 1,
                softWrap = false
            )
            if (planName.isNotBlank()) {
                PlanBadge(planName = planName, isTrial = isTrial, isExpired = expired)
            }
        }

        Spacer(modifier = Modifier.height(11.dp))

        // --- Time left ---
        Row(verticalAlignment = Alignment.CenterVertically) {
            AstraIcon(AstraIconKind.CLOCK, iconSize = 13.dp, tint = timeAccent)
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = if (expired) "Подписка истекла"
                else SubscriptionExpiry.humanLeftPrecise(expiresAtIso).ifBlank { "Бессрочно" },
                color = if (expired) Color(0xFFFCA5A5) else Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false
            )
        }
        if (!expired) {
            val until = SubscriptionExpiry.humanDate(expiresAtIso)
            if (until.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "до $until",
                    color = CyberTextDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        Spacer(modifier = Modifier.height(11.dp))
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0x14FFFFFF)))
        Spacer(modifier = Modifier.height(11.dp))

        // --- Traffic ---
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ТРАФИК ЗА МЕСЯЦ",
                color = CyberTextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                maxLines = 1,
                softWrap = false
            )
            Text(
                text = if (unlimited) "Без лимита" else "${(usedFraction * 100).toInt()}%",
                color = trafficAccent,
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                softWrap = false
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = if (unlimited) "Без лимита"
                else formatBytesCompact((limitBytes - usedBytes).coerceAtLeast(0L)),
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false
            )
            if (!unlimited) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "осталось из ${formatBytesCompact(limitBytes)}",
                    color = CyberTextDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(7.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(Color(0x1FFFFFFF))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(if (unlimited) 1f else animatedFraction)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(99.dp))
                    .background(Brush.horizontalGradient(listOf(trafficAccent.copy(alpha = 0.75f), trafficAccent)))
            )
        }
        val resetLabel = SubscriptionExpiry.humanDate(resetAtIso)
        if (resetLabel.isNotBlank() || !unlimited) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = buildString {
                    if (!unlimited) append("Израсходовано ${formatBytesCompact(usedBytes)}")
                    if (resetLabel.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append("сброс $resetLabel")
                    }
                },
                color = CyberTextDim,
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (expired || expiringSoon || trafficCritical) {
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onRenew,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (trafficCritical || expired) CyberRed else CyberAmber
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = when {
                        expired -> "Продлить подписку"
                        trafficCritical -> "Трафик заканчивается — продлить"
                        else -> "Продлить заранее"
                    },
                    color = if (trafficCritical || expired) Color.White else Color(0xFF1A1206),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/** One label/value line inside the profile facts block. */
@Composable
private fun FactRow(
    label: String,
    value: String,
    valueColor: Color = Color.White,
    mono: Boolean = false,
    action: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = CyberTextMuted,
            fontSize = 11.5.sp,
            maxLines = 1,
            softWrap = false
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = value,
                color = valueColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                maxLines = 1,
                softWrap = false
            )
            if (action != null) {
                Spacer(modifier = Modifier.width(6.dp))
                action()
            }
        }
    }
}

/**
 * Full customer dossier for the Profile tab: plan, remaining time, traffic, devices and the
 * connection account itself. Everything a user (or the owner supporting them) needs to answer
 * "what exactly do I have?" in one place, instead of hunting across three tabs.
 */
@Composable
fun CustomerFactsCard(
    manifest: SubscriptionManifest?,
    planName: String,
    isTrial: Boolean,
    serverLabel: String,
    transportLabel: String,
    modifier: Modifier = Modifier,
    onCopyIp: () -> Unit = {},
    onResetDevices: (() -> Unit)? = null,
    resetEnabled: Boolean = true
) {
    val expiresAt = manifest?.expiresAt.orEmpty()
    val expired = manifest != null && SubscriptionExpiry.isExpired(expiresAt)
    val hoursLeft = SubscriptionExpiry.hoursLeft(expiresAt)
    val timeColor = when {
        expired -> CyberRed
        hoursLeft != null && hoursLeft in 0..72 -> CyberAmber
        else -> CyberEmeraldBright
    }
    val unlimited = (manifest?.trafficLimitBytes ?: 0L) <= 0L
    val usedFraction = if (manifest == null || unlimited) 0f
    else (manifest.trafficUsedBytes.toFloat() / manifest.trafficLimitBytes.toFloat()).coerceIn(0f, 1f)
    val trafficColor = when {
        unlimited -> CyberCyan
        usedFraction >= 0.85f -> CyberRed
        usedFraction >= 0.65f -> CyberAmber
        else -> CyberEmeraldBright
    }

    PanelCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ДАННЫЕ КЛИЕНТА",
                color = CyberTextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                maxLines = 1,
                softWrap = false
            )
            if (planName.isNotBlank()) {
                PlanBadge(planName = planName, isTrial = isTrial, isExpired = expired)
            }
        }
        Spacer(modifier = Modifier.height(6.dp))

        if (manifest == null) {
            Text(
                text = "Активируйте ключ доступа — здесь появится тариф, срок и трафик",
                color = CyberTextDim,
                fontSize = 12.sp
            )
            return@PanelCard
        }

        FactRow(label = "Тариф", value = manifest.planName.ifBlank { planName.ifBlank { "—" } },
            valueColor = Color.White)
        FactRow(
            label = "Статус",
            value = when {
                expired -> "Истекла"
                manifest.allowed -> "Активна"
                else -> manifest.blockReasonRaw.ifBlank { "Приостановлена" }
            },
            valueColor = when {
                expired -> CyberRed
                manifest.allowed -> CyberEmeraldBright
                else -> CyberAmber
            }
        )
        FactRow(
            label = "Осталось",
            value = if (expired) "—" else SubscriptionExpiry.humanLeftPrecise(expiresAt).ifBlank { "Бессрочно" },
            valueColor = timeColor
        )
        FactRow(
            label = "Действует до",
            value = SubscriptionExpiry.humanDate(expiresAt).ifBlank { "—" },
            valueColor = CyberTextMuted
        )

        Spacer(modifier = Modifier.height(6.dp))
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0x14FFFFFF)))
        Spacer(modifier = Modifier.height(6.dp))

        FactRow(
            label = "Трафик",
            value = if (unlimited) "${formatBytesCompact(manifest.trafficUsedBytes)} · без лимита"
            else "${formatBytesCompact(manifest.trafficUsedBytes)} из ${formatBytesCompact(manifest.trafficLimitBytes)}",
            valueColor = trafficColor
        )
        if (!unlimited) {
            FactRow(
                label = "Остаток трафика",
                value = formatBytesCompact((manifest.trafficLimitBytes - manifest.trafficUsedBytes).coerceAtLeast(0L)),
                valueColor = trafficColor,
                mono = true
            )
        }
        val resetLabel = SubscriptionExpiry.humanDate(manifest.trafficResetAt)
        if (resetLabel.isNotBlank()) {
            FactRow(label = "Сброс счётчика", value = resetLabel, valueColor = CyberTextMuted)
        }
        FactRow(
            label = "Устройства",
            value = "${manifest.devicesUsed} из ${manifest.maxDevices}",
            valueColor = if (manifest.devicesUsed >= manifest.maxDevices) CyberAmber else Color.White,
            action = onResetDevices?.let { reset ->
                {
                    Text(
                        text = "Отвязать чужие",
                        color = if (resetEnabled) CyberCyan else CyberTextDim,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .pressable(
                                scaleDown = 0.94f,
                                haptic = false,
                                enabled = resetEnabled,
                                accessibilityLabel = "Отвязать другие устройства от подписки",
                                accessibilityStateDescription = if (resetEnabled) null else "Недоступно",
                                onClick = { if (resetEnabled) reset() }
                            )
                            .padding(vertical = 8.dp)
                    )
                }
            }
        )

        Spacer(modifier = Modifier.height(6.dp))
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0x14FFFFFF)))
        Spacer(modifier = Modifier.height(6.dp))

        FactRow(
            label = "IP в VPN",
            value = manifest.assignedIp.ifBlank { "—" },
            mono = true,
            action = {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .pressable(
                            scaleDown = 0.9f,
                            haptic = false,
                            accessibilityLabel = "Скопировать IP-адрес VPN",
                            onClick = onCopyIp
                        )
                ) {
                    AstraIcon(kind = AstraIconKind.COPY, iconSize = 13.dp, tint = CyberCyan)
                }
            }
        )
        FactRow(label = "Сервер", value = serverLabel.ifBlank { "—" })
        FactRow(label = "Протокол", value = transportLabel.ifBlank { "UDP / TLS 1.3" })
        FactRow(
            label = "Ключ",
            value = manifest.subscriptionToken.take(12) + "…",
            mono = true,
            valueColor = CyberTextDim
        )
    }
}
