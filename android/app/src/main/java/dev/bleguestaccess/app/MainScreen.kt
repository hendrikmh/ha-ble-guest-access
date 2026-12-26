package dev.bleguestaccess.app

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat

private enum class Screen { HOUSE, SCANNER, ABOUT }

/** Chooses between the house, the scanner and the explanations. */
@Composable
fun MainScreen(house: HouseConnection) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOUSE) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val askForCamera = rememberLauncherForActivityResult(RequestPermission()) { isGranted ->
        if (isGranted) screen = Screen.SCANNER else cameraDenied = true
    }

    when (screen) {
        Screen.HOUSE -> HouseScreen(
            house,
            onScan = {
                if (context.isAllowed(Manifest.permission.CAMERA)) {
                    screen = Screen.SCANNER
                } else {
                    askForCamera.launch(Manifest.permission.CAMERA)
                }
            },
            onAbout = { screen = Screen.ABOUT })
        Screen.SCANNER -> ScannerScreen(
            onCode = {
                screen = Screen.HOUSE
                house.accept(it)
            },
            onClose = { screen = Screen.HOUSE })
        Screen.ABOUT -> AboutScreen(onClose = { screen = Screen.HOUSE })
    }

    if (cameraDenied) {
        SettingsDialog(R.string.camera_denied, R.string.camera_denied_detail) {
            cameraDenied = false
        }
    }
    house.errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = house::dismissError,
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = house::dismissError) { Text(stringResource(R.string.ok)) }
            })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HouseScreen(house: HouseConnection, onScan: () -> Unit, onAbout: () -> Unit) {
    var confirmsLeaving by rememberSaveable { mutableStateOf(false) }
    /** The last stage of the connection has been shown. */
    var hasArrived by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(house.status) {
        if (!house.status.showsFunctions) hasArrived = false
        if (house.status == Status.Resting) hasArrived = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        house.clientName ?: stringResource(R.string.app_name), maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                },
                actions = {
                    if (house.status == Status.Connected) SignalIcon(house.signal)
                    MoreMenu(house, onScan, onAbout, onLeave = { confirmsLeaving = true })
                })
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            when (val status = house.status) {
                Status.NoInvitation -> Message(
                    R.string.welcome, stringResource(R.string.welcome_detail), R.drawable.home
                ) {
                    Button(onClick = onScan) { Text(stringResource(R.string.scan)) }
                    OutlinedButton(onClick = house::startDemo) {
                        Text(stringResource(R.string.try_demo))
                    }
                }
                is Status.AccessLost -> Message(
                    status.reason, stringResource(R.string.ask_for_new_code), R.drawable.person_off
                ) {
                    Button(onClick = onScan) { Text(stringResource(R.string.scan)) }
                }
                is Status.Unavailable -> BluetoothMessage(status.problem, onRetry = house::resume)
                is Status.Stopped -> Message(
                    R.string.not_connected, stringResource(status.reason), R.drawable.pause_circle
                ) {
                    Button(onClick = house::resume) { Text(stringResource(R.string.connect)) }
                }
                Status.Resting, Status.Reconnecting -> FunctionList(house)
                Status.Searching, Status.Connected ->
                    if (status == Status.Connected && hasArrived) {
                        FunctionList(house)
                    } else {
                        ConnectingView(house.stage, house.isDemo, onFinish = { hasArrived = true })
                    }
            }
        }
    }

    if (confirmsLeaving) {
        AlertDialog(
            onDismissRequest = { confirmsLeaving = false },
            title = { Text(stringResource(R.string.remove_question)) },
            text = { Text(stringResource(R.string.remove_detail)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmsLeaving = false
                        house.leaveHouse()
                    }
                ) {
                    Text(
                        stringResource(R.string.remove_access),
                        color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmsLeaving = false }) {
                    Text(stringResource(R.string.cancel))
                }
            })
    }
}

@Composable
private fun MoreMenu(
    house: HouseConnection, onScan: () -> Unit, onAbout: () -> Unit, onLeave: () -> Unit,
) {
    var isOpen by remember { mutableStateOf(false) }

    @Composable
    fun Item(@StringRes text: Int, @DrawableRes icon: Int, action: () -> Unit) {
        DropdownMenuItem(
            text = { Text(stringResource(text)) },
            leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
            onClick = {
                isOpen = false
                action()
            })
    }

    Box {
        IconButton(onClick = { isOpen = true }) {
            Icon(painterResource(R.drawable.more_vert), stringResource(R.string.more))
        }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            if (house.isDemo) {
                Item(R.string.leave_demo, R.drawable.cancel, house::leaveDemo)
            } else if (house.status != Status.NoInvitation) {
                if (house.status == Status.Connected) {
                    Item(R.string.reconnect, R.drawable.refresh, house::reconnect)
                }
                Item(R.string.scan_new, R.drawable.qr_code_scanner, onScan)
                Item(R.string.remove_access, R.drawable.delete, onLeave)
            }
            Item(R.string.about, R.drawable.info, onAbout)
        }
    }
}

/** Says why Bluetooth does not work, and offers what helps. */
@Composable
private fun BluetoothMessage(problem: BluetoothProblem, onRetry: () -> Unit) {
    val activity = LocalActivity.current
    var isDenied by rememberSaveable { mutableStateOf(false) }
    var wasAsked by rememberSaveable { mutableStateOf(false) }
    val turnOn = rememberLauncherForActivityResult(StartActivityForResult()) { onRetry() }
    val ask = rememberLauncherForActivityResult(RequestMultiplePermissions()) { answers ->
        if (answers.values.all { it }) {
            onRetry()
        } else {
            // Android no longer asks after the user has refused twice.
            isDenied = activity != null && answers.keys.none {
                ActivityCompat.shouldShowRequestPermissionRationale(activity, it)
            }
        }
    }
    LaunchedEffect(problem) {
        // Like on the iPhone, the question comes right after the scan.
        if (problem == BluetoothProblem.NotAllowed && !wasAsked) {
            wasAsked = true
            ask.launch(bluetoothPermissions.toTypedArray())
        }
    }

    val detail = when (problem) {
        BluetoothProblem.Off -> stringResource(R.string.bluetooth_off)
        BluetoothProblem.NotAllowed -> stringResource(R.string.bluetooth_not_allowed)
        BluetoothProblem.NotSupported -> stringResource(R.string.bluetooth_not_supported)
        BluetoothProblem.CannotAdvertise -> stringResource(R.string.bluetooth_cannot_advertise)
        is BluetoothProblem.Failed -> stringResource(R.string.bluetooth_failed, problem.code)
    }
    Message(R.string.bluetooth_not_ready, detail, R.drawable.bluetooth_disabled) {
        when (problem) {
            BluetoothProblem.Off ->
                Button(onClick = { turnOn.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }) {
                    Text(stringResource(R.string.turn_on))
                }
            BluetoothProblem.NotAllowed ->
                Button(onClick = { ask.launch(bluetoothPermissions.toTypedArray()) }) {
                    Text(stringResource(R.string.allow))
                }
            is BluetoothProblem.Failed ->
                Button(onClick = onRetry) { Text(stringResource(R.string.try_again)) }
            BluetoothProblem.NotSupported, BluetoothProblem.CannotAdvertise -> {}
        }
    }
    if (isDenied) {
        SettingsDialog(R.string.bluetooth_denied, R.string.bluetooth_denied_detail) {
            isDenied = false
        }
    }
}

@Composable
private fun Message(
    @StringRes title: Int, description: String, @DrawableRes icon: Int,
    actions: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painterResource(icon), contentDescription = null, Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            stringResource(title), style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center)
        Text(
            description, Modifier.widthIn(max = 400.dp).padding(bottom = 12.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        actions()
    }
}

/** For permissions that only the system settings can still grant. */
@Composable
fun SettingsDialog(@StringRes title: Int, @StringRes detail: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(detail)) },
        confirmButton = {
            TextButton(
                onClick = {
                    onClose()
                    context.openSettings(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.fromParts("package", context.packageName, null)))
                }
            ) { Text(stringResource(R.string.open_settings)) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) }
        })
}

/** Some devices leave out some of the settings pages. */
fun Context.openSettings(intent: Intent) {
    try {
        startActivity(intent)
    } catch (error: ActivityNotFoundException) {
        Log.w("GuestAccess", "no settings page", error)
    }
}
