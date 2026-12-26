package dev.bleguestaccess.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/** Why Bluetooth cannot be used right now. */
sealed interface BluetoothProblem {
    data object Off : BluetoothProblem
    data object NotAllowed : BluetoothProblem
    data object NotSupported : BluetoothProblem

    /** Bluetooth exists, but other devices cannot connect to this one. */
    data object CannotAdvertise : BluetoothProblem
    data class Failed(val code: Int) : BluetoothProblem
}

/**
 * Offers a way for the house to connect, and carries whole messages. It knows
 * nothing about their content.
 *
 * Anyone nearby can connect, so there can be more than one central until the
 * house has proved its identity. Everything happens on the main thread.
 */
interface HouseLink {
    interface Listener {
        fun onReady()
        fun onProblem(problem: BluetoothProblem)
        fun onOpen(central: String)
        fun onMessage(message: ByteArray, central: String)

        /** Also called when the central broke the packet format. */
        fun onClose(central: String)
    }

    var listener: Listener?

    /** Becomes connectable. */
    fun open()

    /** Stops being connectable and ends all connections, after what was sent last. */
    fun close()

    /** Ends the connection to one central. */
    fun drop(central: String)

    /** Forgets everything, so that [open] starts from the beginning. */
    fun reset()

    /**
     * Stops inviting others while the house is connected. The next [open]
     * starts again.
     */
    fun stopAdvertising()

    fun send(message: ByteArray, central: String)
}

/** The permissions that connecting needs; none need a question up to Android 11. */
val bluetoothPermissions: List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN)
    } else {
        emptyList()
    }

fun Context.isAllowed(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

// The permissions are checked in start().
@SuppressLint("MissingPermission")
class PeripheralLink(private val context: Context) : HouseLink {
    private class Peer(val device: BluetoothDevice, val packetSize: Int) {
        val outgoing = ArrayDeque<ByteArray>()
        val reassembler = Framing.Reassembler()

        /** Android wants to finish one packet before it takes the next one. */
        var isSending = false

        /** The app is done with it, and only sends what is left. */
        var isClosing = false
    }

    override var listener: HouseLink.Listener? = null

    private val handler = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var callback: ServerCallback? = null
    private var toHouse: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising: AdvertiseCallback? = null
    private var isReady = false
    private var isObserving = false
    private var wantsConnection = false
    private val peers = mutableMapOf<String, Peer>()

    /** Agreed for a connection before the central subscribes. */
    private val packetSizes = mutableMapOf<String, Int>()

    override fun open() {
        wantsConnection = true
        observeBluetooth()
        if (server == null) {
            start()
        } else if (isReady) {
            listener?.onReady()
            advertise()
        }
    }

    override fun close() {
        wantsConnection = false
        stopAdvertising()
        peers.values.toList().forEach(::finish)
    }

    override fun drop(central: String) {
        peers[central]?.let(::finish)
    }

    override fun reset() {
        stopAdvertising()
        server?.let { server ->
            if (manager?.adapter?.isEnabled == true) {
                peers.values.forEach { server.cancelConnection(it.device) }
            }
            server.close()
        }
        server = null
        callback = null
        toHouse = null
        isReady = false
        peers.clear()
        packetSizes.clear()
    }

    override fun send(message: ByteArray, central: String) {
        val peer = peers[central]?.takeUnless { it.isClosing } ?: return
        peer.outgoing += Framing.split(message, peer.packetSize)
        transmit(peer)
    }

    private fun start() {
        val adapter = manager?.adapter
        when {
            adapter == null -> return fail(BluetoothProblem.NotSupported)
            !bluetoothPermissions.all(context::isAllowed) ->
                return fail(BluetoothProblem.NotAllowed)
            !adapter.isEnabled -> return fail(BluetoothProblem.Off)
        }
        // isMultipleAdvertisementSupported is not checked, because some devices
        // report false and still advertise. A missing advertiser is final.
        advertiser = adapter.bluetoothLeAdvertiser
            ?: return fail(BluetoothProblem.CannotAdvertise)

        val toHouse = BluetoothGattCharacteristic(
            TO_HOUSE, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        // Unlike iOS, Android leaves the subscription to the app.
        toHouse.addDescriptor(
            BluetoothGattDescriptor(
                SUBSCRIPTION,
                BluetoothGattDescriptor.PERMISSION_READ or
                    BluetoothGattDescriptor.PERMISSION_WRITE))
        val toPhone = BluetoothGattCharacteristic(
            TO_PHONE, BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE)
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(toHouse)
        service.addCharacteristic(toPhone)

        val callback = ServerCallback()
        this.callback = callback
        this.toHouse = toHouse
        val server = manager.openGattServer(context, callback)
        this.server = server
        // It continues in onServiceAdded.
        if (server?.addService(service) != true) fail(BluetoothProblem.Failed(NO_SERVER))
    }

    private fun fail(problem: BluetoothProblem) {
        Log.w(TAG, "problem: $problem")
        endServer()
        listener?.onProblem(problem)
    }

    /** Forgets the server and tells the listener about lost connections. */
    private fun endServer() {
        val lost = peers.filterValues { !it.isClosing }.keys.toList()
        reset()
        lost.forEach { listener?.onClose(it) }
    }

    /** Bluetooth may be turned off and on at any time. */
    private fun observeBluetooth() {
        if (isObserving) return
        isObserving = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_ON ->
                        if (wantsConnection && server == null) start()
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF ->
                        if (server != null) fail(BluetoothProblem.Off)
                }
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED)
    }

    /**
     * Also runs during a connection: proxies can only measure the signal
     * strength of advertisements.
     */
    private fun advertise() {
        if (!isReady || !wantsConnection || advertising != null) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        // The device name would not fit next to the UUID, and nobody needs it.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE))
            .build()
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.i(TAG, "advertising")
            }

            override fun onStartFailure(errorCode: Int) {
                handler.post {
                    if (advertising !== this) return@post
                    advertising = null
                    fail(
                        if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                            BluetoothProblem.CannotAdvertise
                        } else {
                            BluetoothProblem.Failed(errorCode)
                        })
                }
            }
        }
        advertising = callback
        advertiser?.startAdvertising(settings, data, callback)
    }

    override fun stopAdvertising() {
        val callback = advertising ?: return
        advertising = null
        // Android refuses this call while Bluetooth is off.
        if (manager?.adapter?.isEnabled == true) advertiser?.stopAdvertising(callback)
    }

    private fun transmit(peer: Peer) {
        val server = server ?: return
        val toHouse = toHouse ?: return
        if (peer.isSending) return
        val packet = peer.outgoing.removeFirstOrNull() ?: return
        peer.isSending = true
        val isAccepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(peer.device, toHouse, false, packet) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            toHouse.value = packet
            @Suppress("DEPRECATION")
            server.notifyCharacteristicChanged(peer.device, toHouse, false)
        }
        // Later, because the caller may not expect the connection to end now.
        if (!isAccepted) handler.post { lose(peer) }
    }

    /**
     * Lets the last message out and then disconnects. The house normally
     * disconnects first, because the app has said goodbye.
     */
    private fun finish(peer: Peer) {
        if (peer.isClosing) return
        peer.isClosing = true
        handler.postDelayed({
            if (peers[peer.device.address] === peer) {
                peers.remove(peer.device.address)
                server?.cancelConnection(peer.device)
            }
        }, GOODBYE_MS)
    }

    /** The connection is gone or cannot be used any more. */
    private fun lose(peer: Peer) {
        val address = peer.device.address
        if (peers[address] !== peer) return
        peers.remove(address)
        if (peer.isClosing) return
        // Some devices stop advertising when someone connects.
        if (peers.values.all { it.isClosing }) {
            stopAdvertising()
            advertise()
        }
        listener?.onClose(address)
    }

    private inner class ServerCallback : BluetoothGattServerCallback() {
        /** Android calls from other threads, maybe after the server was closed. */
        private fun post(action: () -> Unit) {
            handler.post { if (callback === this) action() }
        }

        private fun respond(device: BluetoothDevice, requestId: Int, status: Int, value: ByteArray? = null) {
            server?.sendResponse(device, requestId, status, 0, value)
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) = post {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                isReady = true
                listener?.onReady()
                advertise()
            } else {
                fail(BluetoothProblem.Failed(NO_SERVER))
            }
        }

        // Android also reports connections of other Bluetooth accessories, so
        // only a subscription counts.
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) =
            post {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    packetSizes.remove(device.address)
                    peers[device.address]?.let(::lose)
                }
            }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = post {
            packetSizes[device.address] = (mtu - ATT_HEADER_SIZE).coerceAtMost(MAXIMUM_VALUE_SIZE)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) = post {
            val value = if (device.address in peers) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            respond(device, requestId, BluetoothGatt.GATT_SUCCESS, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) = post {
            if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_SUCCESS)
            // The same central again: it lost the connection unnoticed.
            // The listener may close the link now.
            peers[device.address]?.let(::lose)
            if (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) &&
                wantsConnection && peers.values.count { !it.isClosing } < MAXIMUM_PEERS
            ) {
                val packetSize = packetSizes[device.address] ?: DEFAULT_PACKET_SIZE
                peers[device.address] = Peer(device, packetSize)
                listener?.onOpen(device.address)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) = post {
            // The packets are complete writes, never parts at an offset.
            val isAccepted =
                characteristic.uuid == TO_PHONE && !preparedWrite && offset == 0
            if (responseNeeded) {
                respond(
                    device, requestId,
                    if (isAccepted) {
                        BluetoothGatt.GATT_SUCCESS
                    } else {
                        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    })
            }
            val peer = peers[device.address]?.takeUnless { it.isClosing }
            if (!isAccepted || peer == null) return@post
            try {
                peer.reassembler.feed(value)?.let { listener?.onMessage(it, device.address) }
            } catch (_: ProtocolException) {
                finish(peer)
                listener?.onClose(device.address)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) =
            post { respond(device, requestId, BluetoothGatt.GATT_SUCCESS) }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = post {
            val peer = peers[device.address] ?: return@post
            peer.isSending = false
            if (status == BluetoothGatt.GATT_SUCCESS) transmit(peer) else lose(peer)
        }
    }

    companion object {
        private const val TAG = "GuestAccessLink"
        val SERVICE: UUID = UUID.fromString("7d3a1001-5b1e-4c7a-9f2d-3e8c61b0a4d1")
        val TO_HOUSE: UUID = UUID.fromString("7d3a1002-5b1e-4c7a-9f2d-3e8c61b0a4d1")
        val TO_PHONE: UUID = UUID.fromString("7d3a1003-5b1e-4c7a-9f2d-3e8c61b0a4d1")
        val SUBSCRIPTION: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Room for strangers next to the house. */
        private const val MAXIMUM_PEERS = 4
        private const val ATT_HEADER_SIZE = 3
        private const val DEFAULT_PACKET_SIZE = 20

        /** The longest value that Bluetooth allows, whatever the packet size. */
        private const val MAXIMUM_VALUE_SIZE = 512
        private const val GOODBYE_MS = 1000L
        private const val NO_SERVER = -1
    }
}
