package dev.bleguestaccess.app

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

/** How to read this device's status broadcasts, as the house sends it. */
@Serializable
data class BroadcastMessage(val key: String, val fields: List<Field>) {
    /**
     * One value in a packet: a choice from [values], or a number that starts at
     * [min] and has [count] possible values with [step] between them.
     */
    @Serializable
    data class Field(
        val id: String,
        val key: String,
        val values: List<String>? = null,
        val min: Double? = null,
        val step: Double? = null,
        val count: Int? = null,
    )
}

/**
 * Reads the states that the house broadcasts while there is no connection.
 * See "Status broadcasts" in protocol/PROTOCOL.md.
 */
class StatusReader(message: BroadcastMessage) {
    sealed interface Value {
        data class Text(val text: String) : Value
        data class Number(val number: Double) : Value
    }

    private val fields = message.fields
    private val encryptionKey: ByteArray
    private val authenticationKey: ByteArray
    private var counter = 0

    init {
        val key = try {
            Base64.getDecoder().decode(message.key)
        } catch (error: IllegalArgumentException) {
            throw ProtocolException("invalid broadcast key", error)
        }
        if (key.size != KEY_SIZE) throw ProtocolException("invalid broadcast key")
        encryptionKey = hmacSha256(key, "encryption".toByteArray())
        authenticationKey = hmacSha256(key, "authentication".toByteArray())
    }

    /**
     * Returns the values by function and key, or null if the packet is for
     * another device, not from the house, or not newer than the last one. A
     * value is null if the house does not know it.
     */
    fun read(packet: ByteArray): Map<String, Map<String, Value?>>? {
        if (packet.size != PACKET_SIZE) return null
        val tag = hmacSha256(authenticationKey, packet.copyOf(TAG_START)).copyOf(TAG_SIZE)
        // The comparison need not take constant time: nobody learns its result.
        if (!tag.contentEquals(packet.copyOfRange(TAG_START, PACKET_SIZE))) return null
        val counter = packet[0].toUByte().toInt() shl 8 or packet[1].toUByte().toInt()
        if (counter <= this.counter) return null
        val readings = unpack(decrypt(packet)) ?: return null
        this.counter = counter
        return readings
    }

    private fun decrypt(packet: ByteArray): ByteArray {
        val firstBlock = packet.copyOf(COUNTER_SIZE).copyOf(16)
        return Cipher.getInstance("AES/CTR/NoPadding").run {
            init(
                Cipher.DECRYPT_MODE, SecretKeySpec(encryptionKey, "AES"),
                IvParameterSpec(firstBlock))
            doFinal(packet, COUNTER_SIZE, TAG_START - COUNTER_SIZE)
        }
    }

    /** Splits one large number, in which every field has a digit with its own base. */
    private fun unpack(states: ByteArray): Map<String, Map<String, Value?>>? {
        // Seven bytes, so this is never negative.
        var number = states.fold(0L) { sum, byte -> sum shl 8 or byte.toUByte().toLong() }
        val result = mutableMapOf<String, MutableMap<String, Value?>>()
        for (field in fields.reversed()) {
            val size = (field.values?.size ?: field.count ?: 0) + 1
            if (size !in 2..1_000_000) return null
            val digit = (number % size).toInt()
            number /= size
            result.getOrPut(field.id, ::mutableMapOf)[field.key] =
                if (digit == 0) null else value(digit - 1, field)
        }
        return result.takeIf { number == 0L }
    }

    private fun value(index: Int, field: BroadcastMessage.Field): Value? {
        field.values?.let { return Value.Text(it[index]) }
        if (field.min == null || field.step == null) return null
        // Without the rounding errors of steps such as 0.1.
        return Value.Number(((field.min + index * field.step) * 1000).roundToLong() / 1000.0)
    }

    companion object {
        const val PACKET_SIZE = 13
        private const val KEY_SIZE = 32
        private const val COUNTER_SIZE = 2
        private const val TAG_SIZE = 4
        private const val TAG_START = PACKET_SIZE - TAG_SIZE
    }
}

/** Scenes and scripts have no state that could be out of date. */
val HouseFunction.hasState get() = kind != "scene" && kind != "script"

/**
 * Returns the function with the values from a broadcast, or null if the
 * broadcast does not tell its state.
 */
fun HouseFunction.updated(reading: Map<String, StatusReader.Value?>): HouseFunction? {
    val text = when (val state = reading["state"] ?: return null) {
        is StatusReader.Value.Text -> state.text
        is StatusReader.Value.Number -> {
            val whole = state.number.toLong()
            if (whole.toDouble() == state.number) whole.toString() else state.number.toString()
        }
    }
    fun number(key: String, old: Double?): Double? =
        if (key in reading) (reading[key] as? StatusReader.Value.Number)?.number else old
    return copy(
        state = text, available = text != "unavailable", value = number("value", value),
        current = number("current", current))
}
