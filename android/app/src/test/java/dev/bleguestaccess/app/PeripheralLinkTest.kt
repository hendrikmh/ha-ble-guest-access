package dev.bleguestaccess.app

import android.app.Application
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
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.ParcelUuid
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/** Android's side of a connection, controlled by the tests. */
private object Radio {
    var isOpen = false
    var callback: BluetoothGattServerCallback? = null
    var service: BluetoothGattService? = null
    val notifications = mutableListOf<ByteArray>()
    val responses = mutableListOf<Int>()
    val cancelled = mutableListOf<String>()
    var advertised: AdvertiseData? = null
    var advertiseCallback: AdvertiseCallback? = null

    fun clear() {
        isOpen = false
        callback = null
        service = null
        advertised = null
        advertiseCallback = null
        notifications.clear()
        responses.clear()
        cancelled.clear()
    }
}

@Implements(BluetoothManager::class)
class RadioManager {
    @Implementation
    fun getAdapter(): BluetoothAdapter = BluetoothAdapter.getDefaultAdapter()

    @Implementation
    fun openGattServer(context: Context, callback: BluetoothGattServerCallback): BluetoothGattServer {
        Radio.isOpen = true
        Radio.callback = callback
        return Shadow.newInstanceOf(BluetoothGattServer::class.java)
    }
}

@Implements(BluetoothGattServer::class)
class RadioServer {
    @Implementation
    fun addService(service: BluetoothGattService): Boolean {
        Radio.service = service
        Radio.callback!!.onServiceAdded(BluetoothGatt.GATT_SUCCESS, service)
        return true
    }

    @Implementation
    fun notifyCharacteristicChanged(
        device: BluetoothDevice, characteristic: BluetoothGattCharacteristic, confirm: Boolean,
    ): Boolean {
        @Suppress("DEPRECATION")
        Radio.notifications += characteristic.value
        return true
    }

    @Implementation
    fun notifyCharacteristicChanged(
        device: BluetoothDevice, characteristic: BluetoothGattCharacteristic, confirm: Boolean,
        value: ByteArray,
    ): Int {
        Radio.notifications += value
        return BluetoothStatusCodes.SUCCESS
    }

    @Implementation
    fun sendResponse(
        device: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray?,
    ): Boolean {
        Radio.responses += status
        return true
    }

    @Implementation
    fun cancelConnection(device: BluetoothDevice) {
        Radio.cancelled += device.address
    }

    @Implementation
    fun close() {
        Radio.isOpen = false
    }
}

@Implements(BluetoothLeAdvertiser::class)
class RadioAdvertiser {
    @Implementation
    fun startAdvertising(
        settings: AdvertiseSettings, data: AdvertiseData, callback: AdvertiseCallback,
    ) {
        assertTrue(settings.isConnectable)
        Radio.advertised = data
        Radio.advertiseCallback = callback
    }

    @Implementation
    fun stopAdvertising(callback: AdvertiseCallback) {
        if (callback === Radio.advertiseCallback) Radio.advertised = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    application = Application::class,
    shadows = [RadioManager::class, RadioServer::class, RadioAdvertiser::class])
class PeripheralLinkTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val adapter = BluetoothAdapter.getDefaultAdapter()
    private val events = mutableListOf<String>()
    private val messages = mutableListOf<ByteArray>()
    private val proxy = adapter.getRemoteDevice("00:11:22:33:44:55")
    private val stranger = adapter.getRemoteDevice("00:11:22:33:44:66")

    private val link by lazy {
        PeripheralLink(context).apply {
            listener = object : HouseLink.Listener {
                override fun onReady() {
                    events += "ready"
                }

                override fun onProblem(problem: BluetoothProblem) {
                    events += "$problem"
                }

                override fun onOpen(central: String) {
                    events += "open $central"
                }

                override fun onMessage(message: ByteArray, central: String) {
                    messages += message
                }

                override fun onClose(central: String) {
                    events += "close $central"
                }
            }
        }
    }

    @Before
    fun prepare() {
        Radio.clear()
        shadowOf(adapter).setEnabled(true)
        shadowOf(context).grantPermissions(*bluetoothPermissions.toTypedArray())
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open() {
        link.open()
        settle()
    }

    private fun subscribe(device: BluetoothDevice, isOn: Boolean = true) {
        val subscription = Radio.service!!.getCharacteristic(PeripheralLink.TO_HOUSE)
            .getDescriptor(PeripheralLink.SUBSCRIPTION)
        Radio.callback!!.onDescriptorWriteRequest(
            device, 1, subscription, false, true, 0,
            if (isOn) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            })
        settle()
    }

    private fun write(device: BluetoothDevice, vararg value: Byte) {
        val toPhone = Radio.service!!.getCharacteristic(PeripheralLink.TO_PHONE)
        Radio.callback!!.onCharacteristicWriteRequest(
            device, 2, toPhone, false, true, 0, value)
        settle()
    }

    private fun disconnect(device: BluetoothDevice) {
        Radio.callback!!.onConnectionStateChange(
            device, 0, BluetoothProfile.STATE_DISCONNECTED)
        settle()
    }

    private fun confirm(device: BluetoothDevice) {
        Radio.callback!!.onNotificationSent(device, BluetoothGatt.GATT_SUCCESS)
        settle()
    }

    @Test
    fun `offers the service and carries messages`() {
        open()
        assertEquals(
            listOf(ParcelUuid(PeripheralLink.SERVICE)), Radio.advertised!!.serviceUuids)
        Radio.callback!!.onMtuChanged(proxy, 53)
        subscribe(proxy)
        assertEquals(listOf("ready", "open ${proxy.address}"), events)
        // Proxies measure the strength of advertisements during the connection.
        assertTrue(Radio.advertised != null)

        val message = ByteArray(120) { it.toByte() }
        link.send(message, proxy.address)
        link.send(byteArrayOf(5), proxy.address)
        // The next packet waits until the last one is out.
        assertEquals(1, Radio.notifications.size)
        repeat(3) { confirm(proxy) }
        assertEquals(listOf(50, 50, 23, 2), Radio.notifications.map { it.size })
        val reassembler = Framing.Reassembler()
        assertArrayEquals(
            message, Radio.notifications.take(3).firstNotNullOf(reassembler::feed))

        write(proxy, 1, 10, 11)
        write(proxy, 0, 12)
        assertArrayEquals(byteArrayOf(10, 11, 12), messages.single())
        assertTrue(Radio.responses.all { it == BluetoothGatt.GATT_SUCCESS })
    }

    @Test
    fun `sends the goodbye before it disconnects`() {
        open()
        subscribe(proxy)
        link.send(ByteArray(25), proxy.address)
        link.close()
        assertEquals(null, Radio.advertised)
        confirm(proxy)
        assertEquals(2, Radio.notifications.size)
        assertTrue(Radio.cancelled.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(proxy.address), Radio.cancelled)
        disconnect(proxy)
        // The listener closed it and need not hear about it.
        assertFalse("close ${proxy.address}" in events)
        // Nobody may subscribe while the app rests.
        subscribe(proxy)
        assertEquals(1, events.count { it.startsWith("open") })
    }

    @Test
    fun `a new connection is not cut by the end of the last one`() {
        open()
        subscribe(proxy)
        link.close()
        link.open()
        subscribe(proxy)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(Radio.cancelled.isEmpty())
        link.send(byteArrayOf(1), proxy.address)
        assertEquals(1, Radio.notifications.size)
    }

    @Test
    fun `reports lost connections and keeps them apart`() {
        open()
        subscribe(proxy)
        subscribe(stranger)
        write(stranger, 9, 9)
        assertEquals("close ${stranger.address}", events.last())
        disconnect(stranger)
        disconnect(proxy)
        assertEquals("close ${proxy.address}", events.last())
        assertTrue(Radio.advertised != null)
        subscribe(proxy)
        subscribe(proxy, isOn = false)
        assertEquals("close ${proxy.address}", events.last())
    }

    @Test
    fun `follows Bluetooth being turned off and on`() {
        shadowOf(adapter).setEnabled(false)
        open()
        assertEquals("Off", events.last())
        turn(true)
        assertEquals("ready", events.last())
        subscribe(proxy)
        turn(false)
        assertEquals(listOf("close ${proxy.address}", "Off"), events.takeLast(2))
        assertFalse(Radio.isOpen)
        link.close()
        turn(true)
        assertFalse(Radio.isOpen)
    }

    private fun turn(on: Boolean) {
        shadowOf(adapter).setEnabled(on)
        context.sendBroadcast(
            Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(
                BluetoothAdapter.EXTRA_STATE,
                if (on) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF))
        settle()
    }

    @Test
    fun `explains when the device cannot advertise`() {
        open()
        Radio.advertiseCallback!!.onStartFailure(
            AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED)
        settle()
        assertEquals("CannotAdvertise", events.last())
        open()
        Radio.advertiseCallback!!.onStartFailure(
            AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS)
        settle()
        assertEquals("Failed(code=2)", events.last())
    }

    @Test
    @Config(sdk = [34])
    fun `needs the permission from Android 12 on`() {
        shadowOf(context).denyPermissions(*bluetoothPermissions.toTypedArray())
        open()
        assertEquals("NotAllowed", events.last())
        assertFalse(Radio.isOpen)
        shadowOf(context).grantPermissions(*bluetoothPermissions.toTypedArray())
        open()
        assertEquals("ready", events.last())
    }
}
