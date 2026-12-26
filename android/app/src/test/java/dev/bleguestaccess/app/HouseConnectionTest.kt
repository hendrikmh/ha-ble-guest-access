package dev.bleguestaccess.app

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LIGHT =
    """{"id":"a1","name":"Light","kind":"light","actions":["on","off"],"state":"off","available":true}"""
private const val SCENE =
    """{"id":"s1","name":"Scene","kind":"scene","actions":["activate"],"state":"","available":true}"""

private class FakeLink : HouseLink {
    override var listener: HouseLink.Listener? = null
    var isOpen = false
    var isAdvertising = false
    var resets = 0
    val dropped = mutableListOf<String>()
    val sent = mutableListOf<Pair<String, ByteArray>>()

    override fun open() {
        isOpen = true
        isAdvertising = true
    }

    override fun close() {
        isOpen = false
        isAdvertising = false
    }

    override fun drop(central: String) {
        dropped += central
    }

    override fun reset() {
        resets++
    }

    override fun stopAdvertising() {
        isAdvertising = false
    }

    override fun send(message: ByteArray, central: String) {
        sent += central to message
    }

    fun take(central: String): ByteArray {
        val index = sent.indexOfFirst { it.first == central }
        return sent.removeAt(index).second
    }
}

private class FakeStore : CredentialStore {
    var saved: Credentials? = null
    override fun load() = saved
    override fun save(credentials: Credentials) {
        saved = credentials
    }

    override fun delete() {
        saved = null
    }
}

private class FakeReceiver : StatusListener {
    var onPacket: ((ByteArray) -> Unit)? = null
    override fun start(onPacket: (ByteArray) -> Unit) {
        this.onPacket = onPacket
    }

    override fun stop() {
        onPacket = null
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HouseConnectionTest {
    private val link = FakeLink()
    private val store = FakeStore()
    private val receiver = FakeReceiver()
    private val house = SimulatedHouse()

    private fun TestScope.newApp() = HouseConnection(
        link, receiver, store, backgroundScope, "Test phone", clock = { currentTime })

    private fun handshake(central: String = "proxy"): SimulatedHouse.Connection {
        link.listener!!.onOpen(central)
        val connection = house.connect()
        link.listener!!.onMessage(connection.answer(link.take(central)), central)
        connection.finish(link.take(central))
        return connection
    }

    private fun SimulatedHouse.Connection.say(json: String, central: String = "proxy") =
        link.listener!!.onMessage(encrypt(json), central)

    private fun SimulatedHouse.Connection.hear(central: String = "proxy"): JsonObject =
        decrypt(link.take(central))

    /** An app that has scanned the code and shows two functions. */
    private fun TestScope.connected(): Pair<HouseConnection, SimulatedHouse.Connection> {
        val app = newApp()
        app.accept(house.qrCode)
        return app to welcome(handshake())
    }

    private fun welcome(connection: SimulatedHouse.Connection) = connection.apply {
        say("""{"t":"welcome","client":"Anna","expires":null}""")
        say("""{"t":"functions","functions":[$LIGHT,$SCENE]}""")
    }

    private fun HouseConnection.light() = functions.first { it.id == "a1" }

    @Test
    fun `scans, connects and controls`() = runTest {
        val app = newApp()
        assertEquals(Status.NoInvitation, app.status)
        app.accept("something else")
        assertEquals(R.string.error_not_an_invitation, app.errorMessage)
        app.accept(house.qrCode)
        assertEquals(Status.Searching, app.status)
        assertTrue(link.isOpen)

        val connection = handshake()
        assertEquals("Test phone", connection.hello.text("device"))
        assertTrue("invitation" in connection.hello)
        assertNotNull(store.saved!!.invitation)
        welcome(connection)
        assertEquals(Status.Connected, app.status)
        assertEquals("Anna", app.clientName)
        assertNull(store.saved!!.invitation)

        app.send("on", app.light())
        assertEquals(setOf("a1"), app.busy)
        val command = connection.hear()
        assertEquals("a1 on", "${command.text("function")} ${command.text("action")}")
        connection.say("""{"t":"result","id":${command.text("id")},"error":"not_allowed"}""")
        assertEquals(emptySet<String>(), app.busy)
        assertEquals(R.string.error_not_allowed, app.errorMessage)
        connection.say("""{"t":"signal","rssi":-67}""")
        assertEquals(-67, app.signal)
    }

    @Test
    fun `does not send the invitation again`() = runTest {
        connected()
        val app = newApp()
        assertEquals(Status.Searching, app.status)
        app.resume()
        assertFalse("invitation" in handshake().hello)
    }

    @Test
    fun `a command without an answer times out`() = runTest {
        val (app) = connected()
        app.send("on", app.light())
        advanceTimeBy(13.seconds)
        assertEquals(R.string.error_timeout, app.errorMessage)
        assertEquals(emptySet<String>(), app.busy)
    }

    @Test
    fun `rests when idle and sends the touched command once after the welcome`() = runTest {
        val (app, connection) = connected()
        connection.say("""{"t":"bye","reason":"idle"}""")
        assertEquals(Status.Resting, app.status)
        assertFalse(link.isOpen)
        assertEquals(2, app.functions.size)

        app.send("off", app.light())
        app.send("on", app.light())
        assertEquals(Status.Reconnecting, app.status)
        assertTrue(link.isOpen)
        assertEquals(setOf("a1"), app.busy)
        val next = handshake()
        assertTrue(link.sent.isEmpty())
        next.say("""{"t":"welcome","client":"Anna","expires":null}""")
        assertEquals("on", next.hear().text("action"))
        assertTrue(link.sent.isEmpty())
        advanceTimeBy(5.seconds)
        next.say("""{"t":"result","id":1,"error":null}""")
        advanceTimeBy(60.seconds)
        assertNull(app.errorMessage)
        assertEquals(Status.Connected, app.status)
    }

    @Test
    fun `gives up when no house comes and drops the command`() = runTest {
        val (app, connection) = connected()
        connection.say("""{"t":"bye","reason":"idle"}""")
        app.send("on", app.light())
        // A stranger does not end the attempt.
        link.listener!!.onOpen("stranger")
        link.listener!!.onMessage(ByteArray(48), "stranger")
        assertEquals(Status.Reconnecting, app.status)
        assertEquals(listOf("stranger"), link.dropped)
        advanceTimeBy(16.seconds)
        assertEquals(Status.Resting, app.status)
        assertEquals(R.string.error_house_not_found, app.errorMessage)
        assertEquals(emptySet<String>(), app.busy)

        app.reconnect()
        link.sent.clear()
        welcome(handshake())
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun `does not repeat a command after a loss`() = runTest {
        val (app, connection) = connected()
        app.send("on", app.light())
        connection.hear()
        link.listener!!.onClose("proxy")
        assertEquals(Status.Resting, app.status)
        assertEquals(R.string.error_connection_lost, app.errorMessage)
        app.dismissError()
        app.reconnect()
        welcome(handshake())
        assertTrue(link.sent.isEmpty())
        advanceTimeBy(20.seconds)
        assertNull(app.errorMessage)
    }

    @Test
    fun `ignores others while the house is connected`() = runTest {
        val (app, connection) = connected()
        link.listener!!.onOpen("stranger")
        assertTrue(link.sent.isEmpty())
        assertEquals(listOf("stranger"), link.dropped)
        assertTrue(link.isOpen)
        assertFalse(link.isAdvertising)
        app.send("on", app.light())
        assertEquals("on", connection.hear().text("action"))
    }

    @Test
    fun `drops strangers once the house has proved its identity`() = runTest {
        val app = newApp()
        app.accept(house.qrCode)
        link.listener!!.onOpen("stranger")
        assertEquals(ConnectionStage.PROXY_FOUND, app.stage)
        handshake()
        assertEquals(listOf("stranger"), link.dropped)
        assertEquals(ConnectionStage.NEGOTIATING, app.stage)
    }

    @Test
    fun `explains why the house says goodbye`() = runTest {
        val expected = mapOf(
            "expired" to Status.Stopped(R.string.stopped_expired),
            "paused" to Status.Stopped(R.string.stopped_paused),
            "something new" to Status.Stopped(R.string.stopped_other),
            "revoked" to Status.AccessLost(R.string.lost_access),
            "unknown" to Status.AccessLost(R.string.lost_access),
            "invitation_invalid" to Status.AccessLost(R.string.lost_invitation))
        for ((reason, status) in expected) {
            val (app, connection) = connected()
            connection.say("""{"t":"bye","reason":"$reason"}""")
            assertEquals(status, app.status)
            assertTrue(app.functions.isEmpty())
            app.resume()
            assertEquals(status is Status.Stopped, app.status == Status.Searching)
        }
    }

    @Test
    fun `stops when a message is forged`() = runTest {
        val (app) = connected()
        link.listener!!.onMessage(ByteArray(30), "proxy")
        assertEquals(Status.Stopped(R.string.stopped_insecure), app.status)
    }

    @Test
    fun `says goodbye in the background and starts afresh`() = runTest {
        val (app, connection) = connected()
        app.suspend()
        assertEquals("bye", connection.hear().text("t"))
        assertFalse(link.isOpen)
        assertTrue(app.functions.isEmpty())
        app.resume()
        assertEquals(1, link.resets)
        assertEquals(Status.Searching, app.status)
        assertTrue(link.isOpen)
        // Not again, for example after a permission dialog.
        app.resume()
        assertEquals(1, link.resets)
    }

    @Test
    fun `the reconnect button ends the connection first`() = runTest {
        val (app, connection) = connected()
        app.reconnect()
        assertEquals("bye", connection.hear().text("t"))
        assertEquals(Status.Reconnecting, app.status)
        welcome(handshake())
        assertEquals(Status.Connected, app.status)
    }

    @Test
    fun `reads the states without a connection`() = runTest {
        val (app, connection) = connected()
        val key = ByteArray(32) { 9 }
        connection.say(
            """{"t":"broadcast","key":"${Base64.getEncoder().encodeToString(key)}","fields":[
            {"id":"a1","key":"state","values":["unavailable","off","on"]}]}""")
        assertNull(receiver.onPacket)
        connection.say("""{"t":"bye","reason":"idle"}""")
        assertTrue(app.hasBroadcasts)
        val receive = receiver.onPacket!!
        assertEquals(emptySet<String>(), app.live)

        receive(packet(key, 5, 3))
        assertEquals("on", app.light().state)
        assertEquals(setOf("a1", "s1"), app.live)
        assertFalse(link.isOpen)
        // Older than the last one.
        receive(packet(key, 4, 2))
        assertEquals("on", app.light().state)
        // The house cannot express the state.
        receive(packet(key, 6, 0))
        assertEquals(setOf("s1"), app.live)
        advanceTimeBy(46.seconds)
        assertEquals(emptySet<String>(), app.live)

        app.reconnect()
        assertNull(receiver.onPacket)
    }

    private fun packet(key: ByteArray, counter: Int, digit: Long): ByteArray {
        val head = byteArrayOf(0, counter.toByte())
        val states = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(
                    hmacSha256(key, "encryption".toByteArray()), "AES"),
                IvParameterSpec(head.copyOf(16)))
            doFinal(ByteArray(6) + digit.toByte())
        }
        val tagKey = hmacSha256(key, "authentication".toByteArray())
        return head + states + hmacSha256(tagKey, head + states).copyOf(4)
    }

    @Test
    fun `explains problems with Bluetooth`() = runTest {
        val app = newApp()
        app.accept(house.qrCode)
        link.listener!!.onProblem(BluetoothProblem.Off)
        assertEquals(Status.Unavailable(BluetoothProblem.Off), app.status)
        link.listener!!.onReady()
        assertEquals(Status.Searching, app.status)
    }

    @Test
    fun `a command does not run when Bluetooth comes back`() = runTest {
        val (app, connection) = connected()
        connection.say("""{"t":"bye","reason":"idle"}""")
        app.send("on", app.light())
        link.listener!!.onProblem(BluetoothProblem.Off)
        link.listener!!.onReady()
        welcome(handshake())
        assertTrue(link.sent.isEmpty())
        advanceTimeBy(20.seconds)
        assertEquals(Status.Connected, app.status)
        assertNull(app.errorMessage)
    }

    @Test
    fun `shows the demo without Bluetooth`() = runTest {
        val app = newApp()
        app.accept(DemoHouse.QR_CODE)
        advanceTimeBy(4.seconds)
        assertEquals(Status.Connected, app.status)
        assertFalse(link.isOpen)
        val scene = app.functions.first { it.id == "good-night" }
        app.send("activate", scene)
        advanceTimeBy(1.seconds)
        assertEquals("off", app.functions.first { it.id == "ceiling" }.state)
        app.leaveDemo()
        assertEquals(Status.NoInvitation, app.status)
        runCurrent()

        app.accept(house.qrCode)
        app.startDemo()
        assertEquals(R.string.error_demo_with_access, app.errorMessage)
        app.leaveHouse()
        assertNull(store.saved)
        assertEquals(Status.NoInvitation, app.status)
    }
}
