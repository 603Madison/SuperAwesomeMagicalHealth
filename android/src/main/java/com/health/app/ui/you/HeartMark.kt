package com.health.app.ui.you

import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.health.app.ui.components.Backdrop
import com.health.app.ui.theme.LocalIsDark

/*
 * The heart: the app icon's (branding/heart/make.py, "E6"), without its tile and sparkle. Solid, a
 * little wider than tall, with the heartbeat cut out so the page shows through: on About's header
 * in the icon's pink lilac to mint (dark) or deeper ones (light); filled in New Hampshire's purple
 * lilac, the heartbeat in white, in the little moment seven taps on the version open. Same path
 * data as make.py and the web's HeartMark.tsx.
 */
object HeartShape {
    /** On a 512 grid, centred on (256, 254.6). */
    const val HEART = "M237.8 370.9L138.5 255.6A76 76 0 1 1 256 159.4A76 76 0 1 1 373.5 255.6L274.2 370.9A24 24 0 0 1 237.8 370.9Z"
    const val ECG = "M168 250L204 250L224 202L262 298L288 236L304 250L344 250"

    /** The heartbeat's outline (ECG stroked 22 wide, round), to cut it out of the heart (even-odd). */
    const val ECG_CUT = "M168 261L204 261A11 11 0 0 0 214.15 254.23L223.74 231.23L251.77 302.05A11 11 0 0 0 272.14 302.25" +
        "L292.24 254.33L296.76 258.28A11 11 0 0 0 304 261L344 261A11 11 0 0 0 355 250A11 11 0 0 0 344 239L308.13 239" +
        "L295.24 227.72A11 11 0 0 0 277.86 231.75L262.29 268.86L234.23 197.95A11 11 0 0 0 213.85 197.77L196.67 239L168 239" +
        "A11 11 0 0 0 157 250A11 11 0 0 0 168 261Z"

    /** As on the icon: a little wider than tall, about the heart's centre. */
    val CENTER = Offset(256f, 254.6f)
    const val SCALE_X = 1.1f
    const val SCALE_Y = 1.03f

    /** The heart alone, with its stroke and a little room: x, y, width, height on the grid. */
    const val LEFT = 88f
    const val TOP = 108f
    const val WIDTH = 336f
    const val HEIGHT = 292f

    /** The icon's pink lilac to mint on a dark page; deeper ones on a light page (3:1 or more against it). */
    val ICON_LIGHT = Color(0xFFA24FE0) to Color(0xFF0A8F6C)
    val ICON_DARK = Color(0xFFE3B8FF) to Color(0xFF7FE3C4)

    /** New Hampshire's purple lilac, light to deep. */
    val LILAC_LIGHT = Color(0xFFD4B8FB) to Color(0xFF7F4FD6)
    val LILAC_DARK = Color(0xFFE6D6FF) to Color(0xFF9A6CF0)
    val LILAC_GLOW = Color(0xFFB98CFF)
}

/** The heart at [width] (292/336 as tall): in the icon's gradient with the heartbeat cut out, or ([lilac]) filled in lilac. */
@Composable
fun HeartMark(width: Dp, modifier: Modifier = Modifier, lilac: Boolean = false) {
    val dark = LocalIsDark.current
    val heart = remember { PathParser().parsePathString(HeartShape.HEART).toPath() }
    val cut = remember { PathParser().parsePathString(HeartShape.HEART + HeartShape.ECG_CUT).toPath().apply { fillType = PathFillType.EvenOdd } }
    val ecg = remember { PathParser().parsePathString(HeartShape.ECG).toPath() }
    val (a, b) = when {
        lilac && dark -> HeartShape.LILAC_DARK
        lilac -> HeartShape.LILAC_LIGHT
        dark -> HeartShape.ICON_DARK
        else -> HeartShape.ICON_LIGHT
    }
    Canvas(modifier.size(width, width * (HeartShape.HEIGHT / HeartShape.WIDTH))) {
        val s = size.width / HeartShape.WIDTH
        translate(-HeartShape.LEFT * s, -HeartShape.TOP * s) {
            scale(s, pivot = Offset.Zero) {
                scale(HeartShape.SCALE_X, HeartShape.SCALE_Y, pivot = HeartShape.CENTER) {
                    if (lilac) {
                        val fill = Brush.linearGradient(listOf(a, b), start = Offset(150f, 130f), end = Offset(330f, 390f))
                        drawPath(heart, fill, style = Fill)
                        drawPath(heart, fill, style = Stroke(20f, join = StrokeJoin.Round))
                        drawPath(ecg, Color.White.copy(alpha = 0.92f), style = Stroke(22f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    } else {
                        // The icon's gradient, top left to bottom right of the heart's box (as make.py).
                        val brush = Brush.linearGradient(listOf(a, b), start = Offset(119.17f, 128.95f), end = Offset(368.47f, 401.54f))
                        drawPath(cut, brush, style = Fill)
                        drawPath(heart, brush, style = Stroke(20f, join = StrokeJoin.Round))
                    }
                }
            }
        }
    }
}

/** The moment, filling the screen over everything: a tap or Back closes it. */
@Composable
fun HeartMoment(line: String?, beatMs: Int, still: Boolean, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        HeartMomentContent(line, beatMs, still, onClose)
    }
}

/**
 * The heart over the aurora, beating every [beatMs] (still, with a soft glow, where less motion is
 * asked for: [still]); "Built with ♥ in New Hampshire, USA", the motto's wink, and [line] (the
 * heart rate; null while it loads).
 */
@Composable
fun HeartMomentContent(line: String?, beatMs: Int, still: Boolean, onClose: () -> Unit) {
    val dark = LocalIsDark.current
    var beat = 1f
    var glow = 0.85f
    if (!still) {
        key(beatMs) {
            val transition = rememberInfiniteTransition(label = "heart")
            val scale by transition.animateFloat(
                1f, 1f,
                infiniteRepeatable(
                    keyframes {
                        durationMillis = beatMs
                        1.09f at (beatMs * 0.12f).toInt()
                        1f at (beatMs * 0.24f).toInt()
                        1.05f at (beatMs * 0.34f).toInt()
                        1f at (beatMs * 0.5f).toInt()
                    },
                ),
                label = "beat",
            )
            beat = scale
            glow = 0.7f + (scale - 1f) * 3.3f
        }
    }
    val love = if (dark) HeartShape.LILAC_DARK.second else HeartShape.LILAC_LIGHT.second
    Backdrop {
        Column(
            Modifier.fillMaxSize()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = "Close", onClick = onClose)
                .systemBarsPadding().padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(260.dp, 240.dp).drawBehind {
                    drawCircle(
                        Brush.radialGradient(listOf(HeartShape.LILAC_GLOW.copy(alpha = if (dark) 0.42f else 0.30f), Color.Transparent), radius = size.minDimension * 0.55f),
                        radius = size.minDimension * 0.55f, alpha = glow.coerceIn(0f, 1f),
                    )
                },
                contentAlignment = Alignment.Center,
            ) {
                HeartMark(168.dp, Modifier.graphicsLayer { scaleX = beat; scaleY = beat; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0.55f) }, lilac = true)
            }
            Spacer(Modifier.height(16.dp))
            val (before, after) = AboutText.BUILT_WITH.split("♥", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            Text(
                buildAnnotatedString {
                    append(before)
                    withStyle(SpanStyle(color = love)) { append("♥") }
                    append(after)
                },
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 300.dp).semantics { contentDescription = AboutText.BUILT_WITH.replace("♥", "love") },
            )
            Spacer(Modifier.height(8.dp))
            Text(AboutText.MOTTO, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            Text(
                line.orEmpty(), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = if (line == null) Modifier.clearAndSetSemantics {} else Modifier,
            )
        }
    }
}
