package dev.bleguestaccess.app

import java.io.ByteArrayOutputStream

/**
 * Splits messages into Bluetooth packets. Each packet starts with one byte:
 * 1 if more packets follow, 0 for the last one.
 */
object Framing {
    private const val MAXIMUM_MESSAGE_SIZE = 32 * 1024

    fun split(message: ByteArray, packetSize: Int): List<ByteArray> {
        val chunk = packetSize - 1
        return message.indices.step(chunk).map { start ->
            val end = minOf(start + chunk, message.size)
            val marker: Byte = if (end == message.size) 0 else 1
            byteArrayOf(marker) + message.copyOfRange(start, end)
        }
    }

    class Reassembler {
        private val buffer = ByteArrayOutputStream()

        /** Returns the message once its last packet has arrived. */
        fun feed(packet: ByteArray): ByteArray? {
            if (packet.size < 2 || packet[0] !in 0..1) throw ProtocolException("malformed packet")
            buffer.write(packet, 1, packet.size - 1)
            if (buffer.size() > MAXIMUM_MESSAGE_SIZE) throw ProtocolException("message too long")
            if (packet[0] != 0.toByte()) return null
            return buffer.toByteArray().also { buffer.reset() }
        }
    }
}
