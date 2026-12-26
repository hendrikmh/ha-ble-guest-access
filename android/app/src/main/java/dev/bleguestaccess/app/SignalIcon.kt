package dev.bleguestaccess.app

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * A rating of the signal strength. The limits are estimates; adjust them after
 * tests in the house.
 */
enum class SignalLevel(@StringRes val title: Int, val bars: Int) {
    GOOD(R.string.signal_good, 4),
    FAIR(R.string.signal_fair, 2),
    WEAK(R.string.signal_weak, 1);

    companion object {
        fun of(rssi: Int) = when {
            rssi >= -70 -> GOOD
            rssi >= -82 -> FAIR
            else -> WEAK
        }
    }
}

/** Signal bars for the top of the screen. */
@Composable
fun SignalIcon(rssi: Int?) {
    val level = rssi?.let(SignalLevel::of)
    val title = stringResource(R.string.bluetooth_signal)
    val value = stringResource(level?.title ?: R.string.unknown)
    val color =
        if (level == SignalLevel.WEAK) Color(0xFFE08A00) else LocalContentColor.current
    Canvas(
        Modifier.padding(8.dp).size(20.dp, 16.dp).semantics {
            contentDescription = title
            stateDescription = value
        }
    ) {
        val width = size.width / 5.5f
        for (bar in 0 until 4) {
            val height = size.height * (bar + 1) / 4
            drawRoundRect(
                color.copy(alpha = if (bar < (level?.bars ?: 0)) 1f else 0.3f),
                topLeft = Offset(bar * width * 1.5f, size.height - height),
                size = Size(width, height), cornerRadius = CornerRadius(width / 3))
        }
    }
}
