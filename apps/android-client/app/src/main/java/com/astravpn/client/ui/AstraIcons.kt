package com.astravpn.client.ui

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Hand-drawn icon set. We deliberately avoid the `material-icons-extended` dependency (adds
 * ~1.5 MB to every APK) and emoji glyphs (they render differently on Xiaomi/Samsung/stock
 * Android and cannot be tinted), so every glyph here is a few vector strokes.
 */
enum class AstraIconKind {
    // Navigation
    BOLT, GLOBE, SHIELD,
    // Transport / speed
    ARROW_DOWN, ARROW_UP, GAUGE,
    // Actions
    COPY, REFRESH, LINK, QR, CHECK, INFO, CHEVRON_RIGHT, CLOSE,
    // Features
    SPLIT, LOCK, BOOT, SUN, DOC, POWER, WIFI, CLOCK, KEY, DOWNLOAD, FILTER, GEAR
}

@Composable
fun AstraIcon(
    kind: AstraIconKind,
    modifier: Modifier = Modifier,
    iconSize: Dp = 20.dp,
    tint: Color = Color.White,
    strokeWidth: Dp = 1.9.dp
) {
    Canvas(modifier = modifier.size(iconSize)) {
        drawAstraGlyph(kind, tint, (size.minDimension * (strokeWidth.value / iconSize.value)).coerceAtLeast(1f))
    }
}

private fun DrawScope.drawAstraGlyph(kind: AstraIconKind, tint: Color, sw: Float) {
    val w = size.width
    val h = size.height
    val cap = StrokeCap.Round
    val join = StrokeJoin.Round
    fun stroke(color: Color = tint, width: Float = sw) = Stroke(width = width, cap = cap, join = join)

    when (kind) {
        AstraIconKind.BOLT -> {
            val p = Path().apply {
                moveTo(w * 0.58f, h * 0.06f)
                lineTo(w * 0.24f, h * 0.56f)
                lineTo(w * 0.47f, h * 0.56f)
                lineTo(w * 0.42f, h * 0.94f)
                lineTo(w * 0.76f, h * 0.44f)
                lineTo(w * 0.53f, h * 0.44f)
                close()
            }
            drawPath(p, tint)
        }

        AstraIconKind.GLOBE -> {
            drawCircle(tint, radius = w * 0.42f, center = Offset(w / 2f, h / 2f), style = stroke())
            drawOval(
                tint,
                topLeft = Offset(w * 0.30f, h * 0.08f),
                size = Size(w * 0.40f, h * 0.84f),
                style = stroke()
            )
            drawLine(tint, Offset(w * 0.08f, h / 2f), Offset(w * 0.92f, h / 2f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.15f, h * 0.30f), Offset(w * 0.85f, h * 0.30f), sw * 0.8f, cap = cap)
            drawLine(tint, Offset(w * 0.15f, h * 0.70f), Offset(w * 0.85f, h * 0.70f), sw * 0.8f, cap = cap)
        }

        AstraIconKind.SHIELD -> {
            val p = Path().apply {
                moveTo(w * 0.50f, h * 0.08f)
                lineTo(w * 0.88f, h * 0.24f)
                lineTo(w * 0.88f, h * 0.50f)
                cubicTo(w * 0.88f, h * 0.73f, w * 0.71f, h * 0.87f, w * 0.50f, h * 0.94f)
                cubicTo(w * 0.29f, h * 0.87f, w * 0.12f, h * 0.73f, w * 0.12f, h * 0.50f)
                lineTo(w * 0.12f, h * 0.24f)
                close()
            }
            drawPath(p, tint)
        }

        AstraIconKind.ARROW_DOWN -> {
            drawLine(tint, Offset(w / 2f, h * 0.14f), Offset(w / 2f, h * 0.84f), sw * 1.1f, cap = cap)
            drawLine(tint, Offset(w / 2f, h * 0.84f), Offset(w * 0.22f, h * 0.58f), sw * 1.1f, cap = cap)
            drawLine(tint, Offset(w / 2f, h * 0.84f), Offset(w * 0.78f, h * 0.58f), sw * 1.1f, cap = cap)
        }

        AstraIconKind.ARROW_UP -> {
            drawLine(tint, Offset(w / 2f, h * 0.86f), Offset(w / 2f, h * 0.16f), sw * 1.1f, cap = cap)
            drawLine(tint, Offset(w / 2f, h * 0.16f), Offset(w * 0.22f, h * 0.42f), sw * 1.1f, cap = cap)
            drawLine(tint, Offset(w / 2f, h * 0.16f), Offset(w * 0.78f, h * 0.42f), sw * 1.1f, cap = cap)
        }

        AstraIconKind.GAUGE -> {
            drawArc(
                color = tint,
                startAngle = 160f,
                sweepAngle = 220f,
                useCenter = false,
                topLeft = Offset(w * 0.12f, h * 0.18f),
                size = Size(w * 0.76f, h * 0.76f),
                style = stroke()
            )
            drawLine(tint, Offset(w * 0.50f, h * 0.56f), Offset(w * 0.72f, h * 0.34f), sw, cap = cap)
            drawCircle(tint, radius = sw * 0.9f, center = Offset(w * 0.50f, h * 0.56f))
        }

        AstraIconKind.COPY -> {
            val back = Path().apply {
                moveTo(w * 0.34f, h * 0.10f)
                lineTo(w * 0.86f, h * 0.10f)
                lineTo(w * 0.86f, h * 0.66f)
            }
            drawPath(back, tint, style = stroke())
            val front = Path().apply {
                moveTo(w * 0.64f, h * 0.30f)
                lineTo(w * 0.14f, h * 0.30f)
                lineTo(w * 0.14f, h * 0.90f)
                lineTo(w * 0.64f, h * 0.90f)
                close()
            }
            drawPath(front, tint, style = stroke())
        }

        AstraIconKind.REFRESH -> {
            drawArc(
                color = tint,
                startAngle = 40f,
                sweepAngle = 280f,
                useCenter = false,
                topLeft = Offset(w * 0.12f, h * 0.12f),
                size = Size(w * 0.76f, h * 0.76f),
                style = stroke()
            )
            val head = Path().apply {
                moveTo(w * 0.70f, h * 0.10f)
                lineTo(w * 0.92f, h * 0.24f)
                lineTo(w * 0.74f, h * 0.40f)
            }
            drawPath(head, tint, style = stroke())
        }

        AstraIconKind.LINK -> {
            drawArc(
                color = tint,
                startAngle = 120f,
                sweepAngle = 240f,
                useCenter = false,
                topLeft = Offset(w * 0.04f, h * 0.26f),
                size = Size(w * 0.44f, h * 0.48f),
                style = stroke()
            )
            drawArc(
                color = tint,
                startAngle = -60f,
                sweepAngle = 240f,
                useCenter = false,
                topLeft = Offset(w * 0.52f, h * 0.26f),
                size = Size(w * 0.44f, h * 0.48f),
                style = stroke()
            )
            drawLine(tint, Offset(w * 0.36f, h * 0.50f), Offset(w * 0.64f, h * 0.50f), sw, cap = cap)
        }

        AstraIconKind.QR -> {
            val corner = w * 0.26f
            // three corner brackets
            listOf(
                Offset(w * 0.10f, h * 0.10f),
                Offset(w * 0.64f, h * 0.10f),
                Offset(w * 0.10f, h * 0.64f)
            ).forEach { o ->
                drawRect(tint.copy(alpha = 0.95f), topLeft = o, size = Size(corner, corner), style = stroke())
            }
            drawRect(tint, topLeft = Offset(w * 0.66f, h * 0.66f), size = Size(w * 0.22f, h * 0.22f))
            drawLine(tint, Offset(w * 0.50f, h * 0.62f), Offset(w * 0.50f, h * 0.90f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.62f, h * 0.50f), Offset(w * 0.90f, h * 0.50f), sw, cap = cap)
        }

        AstraIconKind.CHECK -> {
            drawLine(tint, Offset(w * 0.18f, h * 0.54f), Offset(w * 0.42f, h * 0.78f), sw * 1.2f, cap = cap)
            drawLine(tint, Offset(w * 0.42f, h * 0.78f), Offset(w * 0.84f, h * 0.24f), sw * 1.2f, cap = cap)
        }

        AstraIconKind.INFO -> {
            drawCircle(color = tint, radius = w * 0.40f, center = Offset(w * 0.50f, h * 0.50f), style = stroke())
            drawCircle(color = tint, radius = sw * 0.8f, center = Offset(w * 0.50f, h * 0.31f))
            drawLine(tint, Offset(w * 0.50f, h * 0.45f), Offset(w * 0.50f, h * 0.70f), sw * 1.1f, cap = cap)
        }

        AstraIconKind.CHEVRON_RIGHT -> {
            drawLine(tint, Offset(w * 0.36f, h * 0.20f), Offset(w * 0.66f, h * 0.50f), sw * 1.2f, cap = cap)
            drawLine(tint, Offset(w * 0.66f, h * 0.50f), Offset(w * 0.36f, h * 0.80f), sw * 1.2f, cap = cap)
        }

        AstraIconKind.CLOSE -> {
            drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw * 1.1f, cap = cap)
            drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw * 1.1f, cap = cap)
        }

        AstraIconKind.SPLIT -> {
            drawLine(tint, Offset(w * 0.12f, h * 0.50f), Offset(w * 0.50f, h * 0.50f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.82f, h * 0.20f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.82f, h * 0.80f), sw, cap = cap)
            drawCircle(tint, radius = sw * 1.1f, center = Offset(w * 0.12f, h * 0.50f))
        }

        AstraIconKind.GEAR -> {
            // Eight-tooth cog: a ring plus evenly spaced teeth, drawn with strokes so it stays
            // crisp at 12–20 dp in the top bar.
            val cx = w * 0.50f
            val cy = h * 0.50f
            val outer = w * 0.30f
            // NOTE: the 4th positional arg of DrawScope.drawCircle is `style` only when it is
            // passed by name — positionally it is `color`. Pass it by name.
            drawCircle(color = tint, radius = w * 0.11f, center = Offset(cx, cy), style = stroke())
            for (i in 0 until 8) {
                val angle = Math.toRadians((i * 45).toDouble())
                val dx = Math.cos(angle).toFloat()
                val dy = Math.sin(angle).toFloat()
                drawLine(
                    color = tint,
                    start = Offset(cx + dx * w * 0.17f, cy + dy * h * 0.17f),
                    end = Offset(cx + dx * outer, cy + dy * outer),
                    strokeWidth = sw,
                    cap = cap
                )
            }
            drawCircle(color = tint, radius = w * 0.15f, center = Offset(cx, cy), style = stroke(width = sw * 0.8f))
        }

        AstraIconKind.LOCK -> {
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * 0.20f, h * 0.44f),
                size = Size(w * 0.60f, h * 0.46f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.10f, w * 0.10f),
                style = stroke()
            )
            drawArc(
                color = tint,
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(w * 0.31f, h * 0.16f),
                size = Size(w * 0.38f, h * 0.44f),
                style = stroke()
            )
            drawCircle(tint, radius = sw * 0.8f, center = Offset(w * 0.50f, h * 0.66f))
        }

        AstraIconKind.BOOT -> {
            drawCircle(tint, radius = w * 0.26f, center = Offset(w * 0.50f, h * 0.54f), style = stroke())
            drawLine(tint, Offset(w * 0.50f, h * 0.08f), Offset(w * 0.50f, h * 0.40f), sw * 1.2f, cap = cap)
        }

        AstraIconKind.SUN -> {
            drawCircle(tint, radius = w * 0.20f, center = Offset(w * 0.50f, h * 0.50f), style = stroke())
            for (i in 0 until 8) {
                val a = Math.toRadians((i * 45).toDouble())
                val inner = w * 0.30f
                val outer = w * 0.44f
                drawLine(
                    tint,
                    Offset(w * 0.5f + (inner * kotlin.math.cos(a)).toFloat(), h * 0.5f + (inner * kotlin.math.sin(a)).toFloat()),
                    Offset(w * 0.5f + (outer * kotlin.math.cos(a)).toFloat(), h * 0.5f + (outer * kotlin.math.sin(a)).toFloat()),
                    sw,
                    cap = cap
                )
            }
        }

        AstraIconKind.DOC -> {
            val p = Path().apply {
                moveTo(w * 0.24f, h * 0.08f)
                lineTo(w * 0.62f, h * 0.08f)
                lineTo(w * 0.80f, h * 0.28f)
                lineTo(w * 0.80f, h * 0.92f)
                lineTo(w * 0.24f, h * 0.92f)
                close()
            }
            drawPath(p, tint, style = stroke())
            drawLine(tint, Offset(w * 0.36f, h * 0.48f), Offset(w * 0.68f, h * 0.48f), sw * 0.85f, cap = cap)
            drawLine(tint, Offset(w * 0.36f, h * 0.66f), Offset(w * 0.68f, h * 0.66f), sw * 0.85f, cap = cap)
        }

        AstraIconKind.POWER -> {
            drawArc(
                color = tint,
                startAngle = -56f,
                sweepAngle = 292f,
                useCenter = false,
                topLeft = Offset(w * 0.14f, h * 0.16f),
                size = Size(w * 0.72f, h * 0.72f),
                style = stroke()
            )
            drawLine(tint, Offset(w * 0.50f, h * 0.08f), Offset(w * 0.50f, h * 0.46f), sw * 1.15f, cap = cap)
        }

        AstraIconKind.WIFI -> {
            listOf(0.20f to 0.44f, 0.34f to 0.62f, 0.44f to 0.80f).forEach { (start, rad) ->
                drawArc(
                    color = tint,
                    startAngle = 225f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(w * start, h * start),
                    size = Size(w * rad, h * rad),
                    style = stroke(width = sw * 0.95f)
                )
            }
            drawCircle(tint, radius = sw * 0.9f, center = Offset(w * 0.50f, h * 0.78f))
        }

        AstraIconKind.CLOCK -> {
            drawCircle(tint, radius = w * 0.40f, center = Offset(w * 0.50f, h * 0.50f), style = stroke())
            drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.50f, h * 0.26f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.68f, h * 0.60f), sw, cap = cap)
        }

        AstraIconKind.KEY -> {
            drawCircle(tint, radius = w * 0.16f, center = Offset(w * 0.32f, h * 0.34f), style = stroke())
            drawLine(tint, Offset(w * 0.43f, h * 0.45f), Offset(w * 0.82f, h * 0.84f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.66f, h * 0.68f), Offset(w * 0.76f, h * 0.58f), sw * 0.9f, cap = cap)
        }

        AstraIconKind.DOWNLOAD -> {
            drawLine(tint, Offset(w * 0.50f, h * 0.10f), Offset(w * 0.50f, h * 0.62f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.50f, h * 0.62f), Offset(w * 0.28f, h * 0.40f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.50f, h * 0.62f), Offset(w * 0.72f, h * 0.40f), sw, cap = cap)
            drawLine(tint, Offset(w * 0.16f, h * 0.86f), Offset(w * 0.84f, h * 0.86f), sw, cap = cap)
        }

        AstraIconKind.FILTER -> {
            val p = Path().apply {
                moveTo(w * 0.10f, h * 0.18f)
                lineTo(w * 0.90f, h * 0.18f)
                lineTo(w * 0.58f, h * 0.52f)
                lineTo(w * 0.58f, h * 0.86f)
                lineTo(w * 0.42f, h * 0.78f)
                lineTo(w * 0.42f, h * 0.52f)
                close()
            }
            drawPath(p, tint, style = stroke())
        }
    }
}
