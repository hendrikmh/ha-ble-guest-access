package dev.bleguestaccess.app

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One part of a device that this client may see or control. */
@Serializable
data class HouseFunction(
    val id: String,
    val name: String,
    val area: String? = null,
    val kind: String,
    val actions: List<String>,
    val state: String,
    val available: Boolean,
    val value: Double? = null,
    val current: Double? = null,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val unit: String? = null,
    val options: List<String>? = null,
) {
    fun allows(action: String) = action in actions
}

/** The value of a command. */
sealed interface CommandValue {
    data class Number(val number: Double) : CommandValue
    data class Text(val text: String) : CommandValue
}

/** The JSON messages of protocol/PROTOCOL.md, from the phone to the house. */
object PhoneMessage {
    private const val MAXIMUM_DEVICE_LENGTH = 40

    /** [invitation] is only sent until the house has accepted it. */
    fun hello(device: String, invitation: ByteArray?) = encode {
        put("v", 1)
        put("device", device.take(MAXIMUM_DEVICE_LENGTH))
        if (invitation != null) put("invitation", Base64.getEncoder().encodeToString(invitation))
    }

    fun command(id: Int, function: String, action: String, value: CommandValue?) = encode {
        put("t", "command")
        put("id", id)
        put("function", function)
        put("action", action)
        when (value) {
            is CommandValue.Number -> put("value", value.number)
            is CommandValue.Text -> put("value", value.text)
            null -> {}
        }
    }

    /** Tells the house that the app closes. */
    fun goodbye() = encode { put("t", "bye") }

    private fun encode(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject(build).toString().toByteArray()
}

/** The JSON messages of protocol/PROTOCOL.md, from the house to the phone. */
sealed interface HouseMessage {
    data class Welcome(val client: String, val expires: Instant?) : HouseMessage
    data class Functions(val functions: List<HouseFunction>) : HouseMessage
    data class Result(val id: Int, val error: String?) : HouseMessage

    /** How well the house hears this device in dBm, null if it does not know. */
    data class Signal(val rssi: Int?) : HouseMessage

    /** How to read the states without a connection. */
    data class Broadcast(val broadcast: BroadcastMessage) : HouseMessage
    data class Bye(val reason: String) : HouseMessage
    data object Unknown : HouseMessage

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(data: ByteArray): HouseMessage = try {
            val message = json.parseToJsonElement(data.decodeToString()).jsonObject
            when (message.text("t")) {
                "welcome" -> Welcome(
                    client = message.text("client"),
                    expires = message.optional("expires")
                        ?.let { OffsetDateTime.parse(it.content).toInstant() })
                "functions" ->
                    Functions(json.decodeFromJsonElement(message.getValue("functions")))
                "result" ->
                    Result(message.getValue("id").jsonPrimitive.int, message.optional("error")?.content)
                "signal" -> Signal(message.optional("rssi")?.int)
                "broadcast" -> Broadcast(json.decodeFromJsonElement(message))
                "bye" -> Bye(message.text("reason"))
                else -> Unknown
            }
        } catch (error: SerializationException) {
            throw ProtocolException("invalid message", error)
        } catch (error: IllegalArgumentException) {
            throw ProtocolException("invalid message", error)
        } catch (error: NoSuchElementException) {
            throw ProtocolException("incomplete message", error)
        } catch (error: DateTimeParseException) {
            throw ProtocolException("invalid time", error)
        }

        private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

        private fun JsonObject.optional(key: String): JsonPrimitive? =
            get(key)?.takeIf { it !is JsonNull }?.jsonPrimitive
    }
}
