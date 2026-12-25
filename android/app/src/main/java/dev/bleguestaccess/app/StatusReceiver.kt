package dev.bleguestaccess.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.LocationManager
import android.os.Build
import androidx.core.content.getSystemService
import androidx.core.location.LocationManagerCompat
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Listens for the broadcasts of the house. It never connects to anything. */
interface StatusListener {
    /** Calls [onPacket] once for each different packet, also for other devices'. */
    fun start(onPacket: (ByteArray) -> Unit)
    fun stop()
}

/**
 * What Android wants before the app may listen, beyond the Bluetooth
 * permissions. Up to Android 11, every scan counts as a use of the location.
 */
enum class ListeningNeed { LOCATION_PERMISSION, LOCATION_ON }

fun Context.listeningNeed(): ListeningNeed? = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> null
    !isAllowed(Manifest.permission.ACCESS_FINE_LOCATION) -> ListeningNeed.LOCATION_PERMISSION
    getSystemService<LocationManager>()?.let(LocationManagerCompat::isLocationEnabled) == false ->
        ListeningNeed.LOCATION_ON
    else -> null
}

@SuppressLint("MissingPermission")
class StatusReceiver(
    private val context: Context, private val scope: CoroutineScope,
) : StatusListener {
    private var job: Job? = null
    private var scanning: Pair<BluetoothLeScanner, ScanCallback>? = null

    override fun start(onPacket: (ByteArray) -> Unit) {
        if (job != null) return
        val seen = ArrayDeque<ByteBuffer>()
        job = scope.launch {
            // Android slows down long scans and may refuse one after several
            // quick starts, so begin again from time to time.
            while (true) {
                scan { packet ->
                    val content = ByteBuffer.wrap(packet)
                    if (content !in seen) {
                        seen += content
                        if (seen.size > REMEMBERED) seen.removeFirst()
                        onPacket(packet)
                    }
                }
                delay(if (scanning == null) RETRY_MS else RESTART_MS)
                stopScan()
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        stopScan()
    }

    private fun scan(onPacket: (ByteArray) -> Unit) {
        val adapter = context.getSystemService<BluetoothManager>()?.adapter
        if (adapter?.isEnabled != true || context.listeningNeed() != null ||
            !bluetoothPermissions.all(context::isAllowed)
        ) return
        val scanner = adapter.bluetoothLeScanner ?: return
        val callback = object : ScanCallback() {
            // Android calls this on the main thread.
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scanning?.second !== this) return
                result.scanRecord?.bytes?.let(::statusPacket)?.let(onPacket)
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        // Without a filter, because not every device can filter by this kind of
        // data. This works only while the app is on the screen, and that is
        // when it is needed.
        scanner.startScan(null, settings, callback)
        scanning = scanner to callback
    }

    private fun stopScan() {
        val (scanner, callback) = scanning ?: return
        scanning = null
        val adapter = context.getSystemService<BluetoothManager>()?.adapter
        if (adapter?.isEnabled == true) scanner.stopScan(callback)
    }

    private companion object {
        /** Packets are repeated many times. Several devices may have one on air. */
        const val REMEMBERED = 16
        const val RETRY_MS = 5_000L
        const val RESTART_MS = 5 * 60_000L
    }
}

/** Not the UUID that this device advertises. */
private val broadcastService = UUID.fromString("7d3a1004-5b1e-4c7a-9f2d-3e8c61b0a4d1")
private const val SERVICE_DATA_128_BIT = 0x21
private const val UUID_SIZE = 16

/**
 * Finds the packet of the house in an advertisement. Older versions of Android
 * do not read service data with a long UUID, so the app does it.
 */
fun statusPacket(advertisement: ByteArray): ByteArray? {
    val service = ByteBuffer.allocate(UUID_SIZE)
        .putLong(broadcastService.mostSignificantBits)
        .putLong(broadcastService.leastSignificantBits)
        .array().reversedArray()
    var start = 0
    while (start < advertisement.size) {
        val length = advertisement[start].toUByte().toInt()
        val end = start + 1 + length
        if (length == 0 || end > advertisement.size) return null
        if (length == 1 + UUID_SIZE + StatusReader.PACKET_SIZE &&
            advertisement[start + 1].toUByte().toInt() == SERVICE_DATA_128_BIT &&
            advertisement.copyOfRange(start + 2, start + 2 + UUID_SIZE).contentEquals(service)
        ) return advertisement.copyOfRange(start + 2 + UUID_SIZE, end)
        start = end
    }
    return null
}
