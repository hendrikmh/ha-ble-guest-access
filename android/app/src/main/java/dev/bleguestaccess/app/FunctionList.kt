package dev.bleguestaccess.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.text.Collator
import java.time.Instant

/** The areas in the order of their names; functions without one come last. */
private fun List<HouseFunction>.byArea(): List<Pair<String?, List<HouseFunction>>> {
    val byName = Collator.getInstance()
    return groupBy { it.area?.takeIf(String::isNotEmpty) }.toList().sortedWith { one, other ->
        val (first, second) = one.first to other.first
        when {
            first == null -> 1
            second == null -> -1
            else -> byName.compare(first, second)
        }
    }
}

@Composable
fun FunctionList(house: HouseConnection) {
    val areas = remember(house.functions) { house.functions.byArea() }
    LazyColumn(
        Modifier.widthIn(max = 640.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (house.isDemo) {
            item(key = "demo") {
                Section {
                    Note(R.drawable.info, stringResource(R.string.demo_note))
                    TextButton(onClick = house::leaveDemo) {
                        Text(stringResource(R.string.leave_demo))
                    }
                }
            }
        }
        if (house.status == Status.Resting) {
            item(key = "resting") { RestingSection(house) }
        } else if (house.status == Status.Reconnecting) {
            item(key = "resting") {
                Section {
                    Row(
                        Modifier.heightIn(min = 40.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                        Text(stringResource(R.string.reconnecting))
                    }
                }
            }
        }
        if (house.signal?.let(SignalLevel::of) == SignalLevel.WEAK) {
            item(key = "weak") {
                Section { Note(R.drawable.warning, stringResource(R.string.weak_connection)) }
            }
        }
        if (house.functions.isEmpty()) {
            item(key = "empty") { EmptyNote() }
        }
        items(areas, key = { (area, _) -> "area $area" }) { (area, functions) ->
            Section(area ?: stringResource(R.string.other_area)) {
                functions.forEachIndexed { index, function ->
                    if (index > 0) HorizontalDivider()
                    val isCurrent =
                        house.status == Status.Connected || function.id in house.live
                    FunctionRow(house, function, Modifier.alpha(if (isCurrent) 1f else 0.5f))
                }
            }
        }
        item(key = "details") {
            Section {
                val signal = house.signal
                Detail(
                    stringResource(R.string.bluetooth_signal),
                    if (signal == null) {
                        stringResource(R.string.unknown)
                    } else {
                        stringResource(
                            R.string.signal_value,
                            stringResource(SignalLevel.of(signal).title), signal)
                    })
                house.expires?.let {
                    HorizontalDivider()
                    Detail(stringResource(R.string.access_until), it.localized(LocalContext.current))
                }
            }
        }
    }
}

/** Tells whether the states are up to date without a connection. */
@Composable
private fun RestingSection(house: HouseConnection) = Section {
    if (house.live.isEmpty()) {
        Note(R.drawable.sensors_off, stringResource(R.string.states_old))
    } else {
        Note(
            R.drawable.sensors,
            stringResource(
                if (house.live.size == house.functions.size) {
                    R.string.states_live
                } else {
                    R.string.states_partly_live
                }))
    }
    TextButton(onClick = house::reconnect) { Text(stringResource(R.string.reconnect)) }
    if (house.hasBroadcasts) ListeningNote(onAllowed = house::listenIfResting)
}

/** Up to Android 11, listening to the house needs the user's help. */
@Composable
private fun ListeningNote(onAllowed: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var need by remember { mutableStateOf(context.listeningNeed()) }
    var isDenied by rememberSaveable { mutableStateOf(false) }
    fun check() {
        need = context.listeningNeed()
        if (need == null) onAllowed()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { check() }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { answers ->
        check()
        isDenied = need == ListeningNeed.LOCATION_PERMISSION && activity != null &&
            answers.keys.none {
                ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
            }
    }

    when (need) {
        null -> {}
        ListeningNeed.LOCATION_PERMISSION -> {
            HorizontalDivider()
            Note(R.drawable.info, stringResource(R.string.location_permission_note))
            TextButton(
                onClick = {
                    ask.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            ) { Text(stringResource(R.string.allow)) }
        }
        ListeningNeed.LOCATION_ON -> {
            HorizontalDivider()
            Note(R.drawable.info, stringResource(R.string.location_off_note))
            TextButton(
                onClick = {
                    context.openSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
            ) { Text(stringResource(R.string.open_settings)) }
        }
    }
    if (isDenied) {
        SettingsDialog(R.string.location_denied, R.string.location_denied_detail) {
            isDenied = false
        }
    }
}

@Composable
private fun EmptyNote() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.no_functions), style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.no_functions_detail),
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** A group of rows on a card, with an optional title above it. */
@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (title != null) {
            Text(
                title,
                Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp).semantics { heading() },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmall)
        }
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                content = content)
        }
    }
}

@Composable
private fun Note(@DrawableRes icon: Int, text: String) {
    Row(
        Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon), contentDescription = null,
            tint = MaterialTheme.colorScheme.primary)
        Text(text)
    }
}

@Composable
fun Detail(title: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(title, Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Without the year, and with 12 or 24 hours as set on the device. */
private fun Instant.localized(context: Context): String = DateUtils.formatDateTime(
    context, toEpochMilli(),
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_NO_YEAR or
        DateUtils.FORMAT_ABBREV_MONTH)
