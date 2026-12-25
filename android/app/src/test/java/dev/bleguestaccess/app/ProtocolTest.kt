package dev.bleguestaccess.app

import java.io.File
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.double
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Checks the encryption and the messages against protocol/vectors.json. */
class ProtocolTest {
    @Serializable
    private class Vectors(
        val house_static_public: String,
        val phone_static_private: String,
        val phone_ephemeral_private: String,
        val handshake: List<Step>,
        val transport: List<Transport>,
        val broadcast: Broadcast,
    )

    @Serializable
    private class Step(val from: String, val payload: String, val message: String)

    @Serializable
    private class Transport(val from: String, val plaintext: String, val ciphertext: String)

    @Serializable
    private class Broadcast(
        val message: BroadcastMessage, val packet: String, val values: List<Item>)

    @Serializable
    private class Item(val id: String, val key: String, val value: JsonPrimitive)

    private val vectors = Json { ignoreUnknownKeys = true }
        .decodeFromString<Vectors>(File(System.getProperty("vectors")!!).readText())

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun handshake() = Noise.Handshake(
        phoneKey = bytes(vectors.phone_static_private),
        houseKey = bytes(vectors.house_static_public),
        ephemeralKey = bytes(vectors.phone_ephemeral_private))

    @Test
    fun `reproduces the exchange in the vectors`() {
        val phone = handshake()
        assertArrayEquals(bytes(vectors.handshake[0].message), phone.start())
        val result = phone.finish(
            bytes(vectors.handshake[1].message), bytes(vectors.handshake[2].payload))
        assertArrayEquals(bytes(vectors.handshake[2].message), result.message)
        for (item in vectors.transport) {
            if (item.from == "phone") {
                assertArrayEquals(
                    bytes(item.ciphertext), result.sending.encrypt(bytes(item.plaintext)))
            } else {
                assertArrayEquals(
                    bytes(item.plaintext), result.receiving.decrypt(bytes(item.ciphertext)))
            }
        }
        val replayed = bytes(vectors.transport.last { it.from == "house" }.ciphertext)
        assertThrows(ProtocolException::class.java) { result.receiving.decrypt(replayed) }
    }

    @Test
    fun `refuses a fake house`() {
        val phone = handshake()
        phone.start()
        val forged = bytes(vectors.handshake[1].message)
        forged[40] = (forged[40].toInt() xor 1).toByte()
        assertThrows(ProtocolException::class.java) { phone.finish(forged, ByteArray(0)) }
        // A key that would lead to a known secret.
        assertThrows(ProtocolException::class.java) {
            handshake().apply { start() }.finish(ByteArray(48), ByteArray(0))
        }
        assertThrows(ProtocolException::class.java) {
            handshake().apply { start() }.finish(ByteArray(10), ByteArray(0))
        }
    }

    @Test
    fun `splits and joins messages`() {
        for (size in listOf(1, 19, 20, 21, 38, 1000)) {
            val message = ByteArray(size) { it.toByte() }
            val packets = Framing.split(message, 20)
            assertTrue(packets.all { it.size in 2..20 })
            val reassembler = Framing.Reassembler()
            packets.dropLast(1).forEach { assertNull(reassembler.feed(it)) }
            assertArrayEquals(message, reassembler.feed(packets.last()))
        }
    }

    @Test
    fun `refuses malformed packets`() {
        for (packet in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(2, 1))) {
            assertThrows(ProtocolException::class.java) { Framing.Reassembler().feed(packet) }
        }
        val reassembler = Framing.Reassembler()
        assertThrows(ProtocolException::class.java) {
            repeat(100) { reassembler.feed(ByteArray(500) { 1 }) }
        }
    }

    private fun decode(json: String) = HouseMessage.decode(json.toByteArray())

    @Test
    fun `reads the messages of the house`() {
        for (time in listOf("2027-01-02T11:00:00+00:00", "2027-01-02T11:00:00.123456+00:00")) {
            val message = decode("""{"t":"welcome","client":"A","expires":"$time"}""")
            val expires = (message as HouseMessage.Welcome).expires!!
            assertEquals(Instant.parse("2027-01-02T11:00:00Z").epochSecond, expires.epochSecond)
        }
        assertEquals(
            HouseMessage.Welcome("A", null),
            decode("""{"t":"welcome","client":"A","expires":null}"""))
        assertEquals(HouseMessage.Result(1, null), decode("""{"t":"result","id":1,"error":null}"""))
        assertEquals(
            HouseMessage.Result(2, "failed"), decode("""{"t":"result","id":2,"error":"failed"}"""))
        assertEquals(HouseMessage.Signal(-67), decode("""{"t":"signal","rssi":-67}"""))
        assertEquals(HouseMessage.Signal(null), decode("""{"t":"signal","rssi":null}"""))
        assertEquals(HouseMessage.Unknown, decode("""{"t":"later version","x":[]}"""))
        val functions = decode(
            """{"t":"functions","functions":[{"id":"a","name":"N","kind":"climate","actions":
            ["temperature"],"state":"heat","available":true,"value":21,"new":{"x":1}}]}""")
        assertEquals(21.0, (functions as HouseMessage.Functions).functions.single().value!!, 0.0)
        for (json in listOf(
            "", "[]", "1", "{}", """{"t":"bye"}""", """{"t":"welcome","client":"A","expires":"x"}""",
            """{"t":"functions","functions":[{}]}""", """{"t":"result","id":"x"}""", """{"t":{}}""",
        )) {
            assertThrows(json, ProtocolException::class.java) { decode(json) }
        }
    }

    @Test
    fun `writes the messages of the phone`() {
        val hello = Json.parseToJsonElement(
            PhoneMessage.hello("x".repeat(50), ByteArray(16)).decodeToString()).jsonObject
        assertEquals("1", hello.getValue("v").toString())
        assertEquals(40, hello.getValue("device").jsonPrimitive.content.length)
        assertEquals(
            Base64.getEncoder().encodeToString(ByteArray(16)),
            hello.getValue("invitation").jsonPrimitive.content)
        assertEquals("""{"v":1,"device":"A"}""", PhoneMessage.hello("A", null).decodeToString())
        assertEquals(
            """{"t":"command","id":1,"function":"f","action":"temperature","value":21.5}""",
            PhoneMessage.command(1, "f", "temperature", CommandValue.Number(21.5))
                .decodeToString())
    }

    @Test
    fun `reads QR codes`() {
        val content = ByteArray(48) { (it * 5 + 3).toByte() }
        val code = "BLEGUEST1:" + Base64.getUrlEncoder().encodeToString(content)
        val credentials = Credentials.fromQrCode(code)!!
        assertArrayEquals(content.copyOf(32), credentials.houseKey)
        assertArrayEquals(content.copyOfRange(32, 48), credentials.invitation)
        val copy = Credentials.decode(credentials.encode())!!
        assertArrayEquals(credentials.privateKey, copy.privateKey)
        assertArrayEquals(credentials.invitation, copy.invitation)
        assertNull(Credentials.decode(credentials.withoutInvitation().encode())!!.invitation)
        for (other in listOf("https://example.com", "BLEGUEST1:", "BLEGUEST1:AAAA", "BLEGUEST1:?", "")) {
            assertNull(other, Credentials.fromQrCode(other))
        }
    }

    @Test
    fun `reads status broadcasts`() {
        val packet = bytes(vectors.broadcast.packet)
        val reader = StatusReader(vectors.broadcast.message)
        for (index in listOf(0, 1, 5, 11)) {
            val forged = packet.clone()
            forged[index] = (forged[index].toInt() xor 1).toByte()
            assertNull("byte $index", reader.read(forged))
        }
        assertNull(reader.read(packet.copyOf(12)))

        // A tag that fits by chance, with the highest counter and states that make no sense.
        val nonsense = byteArrayOf(-1, -1) + ByteArray(7)
        val key = Base64.getDecoder().decode(vectors.broadcast.message.key)
        val tagKey = hmacSha256(key, "authentication".toByteArray())
        assertNull(reader.read(nonsense + hmacSha256(tagKey, nonsense).copyOf(4)))

        val readings = reader.read(packet)!!
        for (item in vectors.broadcast.values) {
            val expected = when {
                item.value is JsonNull -> null
                item.value.isString -> StatusReader.Value.Text(item.value.content)
                else -> StatusReader.Value.Number(item.value.double)
            }
            assertTrue(item.key in readings.getValue(item.id))
            assertEquals("${item.id} ${item.key}", expected, readings.getValue(item.id)[item.key])
        }
        assertNull("replayed", reader.read(packet))

        fun function(id: String, kind: String) = HouseFunction(
            id = id, name = "N", kind = kind, actions = emptyList(), state = "old",
            available = false, unit = "°C").updated(readings.getValue(id))
        val light = function("a1", "light")!!
        assertEquals(listOf("on", 42.0, true), listOf(light.state, light.value, light.available))
        val heating = function("b2", "climate")!!
        assertEquals(listOf(21.5, 20.3), listOf(heating.value, heating.current))
        assertEquals("-3.7", function("c3", "sensor")!!.state)
        assertNull(function("d4", "cover"))
    }

    @Test
    fun `finds the packet in an advertisement`() {
        val service = bytes("d1a4b0618c3e2d9f7a4c1e5b04103a7d")
        val packet = ByteArray(13) { it.toByte() }
        val data = byteArrayOf(30, 0x21) + service + packet
        assertArrayEquals(packet, statusPacket(data))
        assertArrayEquals(packet, statusPacket(byteArrayOf(2, 1, 6) + data + ByteArray(20)))
        assertNull(statusPacket(data.copyOf(30)))
        assertNull(statusPacket(ByteArray(31)))
        assertNull(statusPacket(byteArrayOf(-1)))
        service[0] = 0
        assertNull(statusPacket(byteArrayOf(30, 0x21) + service + packet))
    }

    @Test
    fun `names the device`() {
        assertEquals("Google Pixel 9", deviceName("Google", "Pixel 9"))
        assertEquals("Samsung SM-S901B", deviceName("samsung", "SM-S901B"))
        assertEquals("OnePlus 9", deviceName("OnePlus", "OnePlus 9"))
    }
}
