package dev.bleguestaccess.app

import android.provider.Settings
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.delay

private val connectedColor = Color(0xFF34A853)

/**
 * Shows the radar and the stages until the house is connected. Calls [onFinish]
 * when the last stage has been visible for a moment.
 */
@Composable
fun ConnectingView(stage: ConnectionStage, isDemo: Boolean, onFinish: () -> Unit) {
    /**
     * Most stages take only a fraction of a second, so each one is shown for a
     * short time.
     */
    var shown by remember { mutableStateOf(ConnectionStage.SEARCHING) }
    LaunchedEffect(stage) {
        if (stage < shown) shown = stage
        while (shown < stage) {
            delay(250)
            shown = ConnectionStage.entries[shown.ordinal + 1]
        }
        if (shown == ConnectionStage.CONNECTED) {
            delay(500)
            onFinish()
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
    ) {
        Radar(shown, Modifier.widthIn(max = 380.dp).fillMaxWidth().aspectRatio(1.5f))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ConnectionStage.entries.forEach { StageRow(it, shown) }
        }
        Text(
            stringResource(if (isDemo) R.string.connecting_demo else R.string.connecting_note),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun StageRow(stage: ConnectionStage, shown: ConnectionStage) {
    val isDone = stage < shown || shown == ConnectionStage.CONNECTED
    val title = stringResource(stage.title)
    val progress = stringResource(
        when {
            isDone -> R.string.stage_done
            stage == shown -> R.string.stage_in_progress
            else -> R.string.stage_not_started
        })
    Row(
        Modifier.clearAndSetSemantics {
            contentDescription = title
            stateDescription = progress
        },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(isDone to (stage == shown), label = "stage") { (isDone, isShown) ->
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                when {
                    isDone -> Icon(
                        painterResource(R.drawable.check_circle), contentDescription = null,
                        tint = connectedColor)
                    isShown -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else -> Icon(
                        painterResource(R.drawable.circle), contentDescription = null,
                        tint = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
        Text(
            title,
            color = if (stage <= shown) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            fontWeight = if (stage == shown) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/**
 * A radar seen at an angle, with this device in the middle. The position of the
 * proxy is only a picture: Bluetooth does not tell the direction.
 */
@Composable
private fun Radar(stage: ConnectionStage, modifier: Modifier) {
    val context = LocalContext.current
    /** In seconds. It stands still if the user has turned animations off. */
    var time by remember { mutableDoubleStateOf(0.0) }
    LaunchedEffect(Unit) {
        val scale = Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        if (scale == 0f) return@LaunchedEffect
        val start = withInfiniteAnimationFrameMillis { it }
        while (true) withInfiniteAnimationFrameMillis { time = (it - start) / 1000.0 }
    }
    val color =
        if (stage == ConnectionStage.CONNECTED) connectedColor else MaterialTheme.colorScheme.primary
    val phoneColor = MaterialTheme.colorScheme.onSurface
    val badgeColor = MaterialTheme.colorScheme.surface
    val phone = painterResource(R.drawable.smartphone)
    val symbol = painterResource(
        when (stage) {
            ConnectionStage.SEARCHING, ConnectionStage.PROXY_FOUND -> R.drawable.cell_tower
            ConnectionStage.NEGOTIATING -> R.drawable.key
            ConnectionStage.CONNECTED -> R.drawable.lock
        })

    Canvas(modifier) {
        val plane = Plane(size)
        drawPath(plane.ring(1.0), color, alpha = 0.08f)
        for (distance in listOf(0.25, 0.5, 0.75, 1.0)) {
            drawPath(plane.ring(distance), color, alpha = 0.35f, style = Stroke(1.dp.toPx()))
        }
        for (angle in listOf(0.0, PI / 2)) {
            drawLine(
                color, plane.point(angle, 1.0), plane.point(angle + PI, 1.0), 1.dp.toPx(),
                alpha = 0.2f)
        }
        if (stage == ConnectionStage.SEARCHING) {
            drawSweep(plane, time, color)
        } else {
            drawProxy(plane, time, color, stage, symbol, badgeColor)
        }
        val foot = plane.point(0.0, 0.0)
        drawOval(
            Color.Black, Offset(foot.x - 14.dp.toPx(), foot.y - 5.dp.toPx()),
            Size(28.dp.toPx(), 10.dp.toPx()), alpha = 0.25f)
        drawSymbol(phone, plane.point(0.0, 0.0, height = 0.14), 44.dp.toPx(), phoneColor)
    }
}

/** Projects points on the radar disc to the screen. */
private class Plane(size: Size) {
    private val center = Offset(size.width / 2, size.height * 0.56f)
    private val radius = min(size.width * 0.42, size.height * 0.8)

    /** Distance and height are relative to the radius of the disc. */
    fun point(angle: Double, distance: Double, height: Double = 0.0): Offset {
        val depth = distance * sin(angle)
        val scale = radius / (1 - 0.22 * depth)
        return center + Offset(
            (distance * cos(angle) * scale).toFloat(), ((depth * 0.45 - height) * scale).toFloat())
    }

    fun ring(distance: Double) = polygon((0 until 72).map { point(it / 72.0 * 2 * PI, distance) })

    fun wedge(start: Double, end: Double) =
        polygon(listOf(point(0.0, 0.0)) + (0..4).map { point(start + (end - start) * it / 4, 1.0) })

    private fun polygon(points: List<Offset>) = Path().apply {
        points.forEachIndexed { index, (x, y) -> if (index == 0) moveTo(x, y) else lineTo(x, y) }
        close()
    }
}

private fun DrawScope.drawSweep(plane: Plane, time: Double, color: Color) {
    val slices = 24
    val width = PI / 2 / slices
    val front = time % 3 / 3 * 2 * PI
    for (slice in 0 until slices) {
        val end = front - slice * width
        drawPath(
            plane.wedge(end - width, end), color, alpha = 0.45f * (1 - slice.toFloat() / slices))
    }
    val wave = time / 2 % 1
    drawPath(
        plane.ring(maxOf(wave, 0.01)), color, alpha = (1 - wave).toFloat(),
        style = Stroke(2.dp.toPx()))
}

private fun DrawScope.drawProxy(
    plane: Plane, time: Double, color: Color, stage: ConnectionStage, symbol: Painter,
    symbolColor: Color,
) {
    val angle = -0.6
    val distance = 0.78
    val top = plane.point(angle, distance, height = 0.3)
    val hand = plane.point(0.0, 0.0, height = 0.2)
    drawLine(color, plane.point(angle, distance), top, 2.dp.toPx())
    if (stage == ConnectionStage.CONNECTED) {
        drawLine(color, hand, top, 3.dp.toPx())
    } else {
        val dash = 4.dp.toPx()
        drawLine(
            color, hand, top, 2.dp.toPx(), alpha = 0.4f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)))
    }
    if (stage == ConnectionStage.NEGOTIATING) {
        for (offset in 0..1) {
            // Dots run back and forth, like the messages of the handshake.
            val position = abs((time + offset) % 2 - 1).toFloat()
            drawCircle(color, 4.dp.toPx(), hand + (top - hand) * position)
        }
    }
    val pulse = 1 + 0.15f * sin(time * 4).toFloat()
    drawCircle(color, 18.dp.toPx() * pulse, top, alpha = 0.25f)
    drawCircle(color, 13.dp.toPx(), top)
    drawSymbol(symbol, top, 16.dp.toPx(), symbolColor)
}

private fun DrawScope.drawSymbol(symbol: Painter, center: Offset, size: Float, color: Color) {
    translate(center.x - size / 2, center.y - size / 2) {
        with(symbol) { draw(Size(size, size), colorFilter = ColorFilter.tint(color)) }
    }
}
