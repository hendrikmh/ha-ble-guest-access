package dev.bleguestaccess.app

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.roundToInt

/** One function with the controls that the house allows. */
@Composable
fun FunctionRow(house: HouseConnection, function: HouseFunction, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(function.name)
                if (function.available && function.kind == "climate") {
                    function.current?.let {
                        SecondaryText(
                            it.withUnit(function.unit), MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (function.id in house.busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            if (function.available) {
                Control(function) { action, value -> house.send(action, function, value) }
            } else {
                SecondaryText(stringResource(R.string.not_available))
            }
        }
        if (function.available && function.allows("brightness")) {
            Brightness(function) { house.send("brightness", function, CommandValue.Number(it)) }
        }
    }
}

@Composable
private fun Control(function: HouseFunction, send: (String, CommandValue?) -> Unit) {
    when {
        function.allows("on") && function.allows("off") -> Switch(
            checked = function.state == "on",
            onCheckedChange = { send(if (it) "on" else "off", null) },
            modifier = Modifier.semantics { contentDescription = function.name })
        function.kind == "climate" ->
            Climate(function) { send("temperature", CommandValue.Number(it)) }
        function.allows("select") -> Choice(function) { send("select", CommandValue.Text(it)) }
        else -> {
            if (function.hasState) SecondaryText(function.stateText())
            for (action in function.actions) {
                if (action != "brightness") ActionButton(action, function) { send(action, null) }
            }
        }
    }
}

@Composable
private fun Brightness(function: HouseFunction, onChange: (Double) -> Unit) {
    /** The position while the user drags it. */
    var dragged by remember { mutableStateOf<Float?>(null) }
    val state = remember { SliderState(trackRange = 1f..100f) }
    state.value = dragged ?: function.value?.toFloat() ?: 1f
    val label = stringResource(R.string.brightness_of, function.name)
    Slider(
        state = state,
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            // Send only the final position, not every step on the way.
            dragged?.let { onChange(it.roundToInt().toDouble()) }
            dragged = null
        },
        modifier = Modifier.semantics { contentDescription = label })
}

@Composable
private fun Climate(function: HouseFunction, onChange: (Double) -> Unit) {
    val target = function.value ?: return
    val low = function.min ?: return
    val high = function.max ?: return
    if (!function.allows("temperature")) return
    val step = function.step ?: 0.5
    fun set(temperature: Double) {
        if (temperature != target) onChange(temperature)
    }
    IconAction(R.drawable.remove, stringResource(R.string.lower, function.name)) {
        set(maxOf(target - step, low))
    }
    val text = target.withUnit(function.unit)
    Text(text, Modifier.semantics { contentDescription = "${function.name}, $text" })
    IconAction(R.drawable.add, stringResource(R.string.raise, function.name)) {
        set(minOf(target + step, high))
    }
}

@Composable
private fun Choice(function: HouseFunction, onChange: (String) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    val options = function.options.orEmpty()
    // The current state may not be one of the options.
    val current =
        if (function.state in options) function.state else stringResource(R.string.choose)
    Box {
        FilledTonalButton(
            onClick = { isOpen = true },
            modifier = Modifier.semantics { contentDescription = "${function.name}, $current" },
        ) { Text(current) }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        isOpen = false
                        if (option != function.state) onChange(option)
                    })
            }
        }
    }
}

@Composable
private fun ActionButton(action: String, function: HouseFunction, onClick: () -> Unit) {
    @Composable
    fun WithIcon(@DrawableRes icon: Int, @StringRes title: Int) =
        IconAction(icon, "${stringResource(title)}, ${function.name}", onClick)

    @Composable
    fun WithText(@StringRes title: Int) {
        val label = "${stringResource(title)}, ${function.name}"
        FilledTonalButton(
            onClick, Modifier.semantics { contentDescription = label },
            contentPadding = PaddingValues(horizontal = 16.dp),
        ) { Text(stringResource(title)) }
    }

    when (action) {
        "open" -> WithIcon(R.drawable.arrow_upward, R.string.open)
        "close" -> WithIcon(R.drawable.arrow_downward, R.string.close)
        "stop" -> WithIcon(R.drawable.stop, R.string.stop)
        "on" -> WithText(R.string.on)
        "off" -> WithText(R.string.off)
        "lock" -> WithText(R.string.lock)
        "unlock" -> WithText(R.string.unlock)
        else -> WithText(R.string.start)
    }
}

@Composable
private fun IconAction(@DrawableRes icon: Int, label: String, onClick: () -> Unit) {
    FilledTonalIconButton(onClick) { Icon(painterResource(icon), label) }
}

@Composable
private fun SecondaryText(text: String, style: TextStyle = LocalTextStyle.current) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
}

private fun HouseFunction.stateText(): String {
    if (unit != null) return "$state $unit"
    return state.split('_').joinToString(" ") { word -> word.replaceFirstChar(Char::titlecase) }
}

private fun Double.withUnit(unit: String?) =
    listOfNotNull(NumberFormat.getInstance().format(this), unit).joinToString(" ")
