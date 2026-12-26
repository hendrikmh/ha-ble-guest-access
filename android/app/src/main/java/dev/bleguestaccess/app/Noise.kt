package dev.bleguestaccess.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/** The other side does not follow the protocol, or is not who it claims to be. */
class ProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The phone's side of Noise_XK_25519_ChaChaPoly_SHA256.
 * See protocol/PROTOCOL.md and https://noiseprotocol.org/noise.html
 *
 * The algorithms come from Bouncy Castle, because Android has X25519 and this
 * form of ChaCha20-Poly1305 only in newer versions.
 */
object Noise {
    private val protocolName = "Noise_XK_25519_ChaChaPoly_SHA256".toByteArray() // exactly 32 bytes
    private val prologue = "ble-guest-access/1".toByteArray()
    const val KEY_SIZE = 32
    const val TAG_SIZE = 16

    fun newPrivateKey(): ByteArray = X25519PrivateKeyParameters(SecureRandom()).encoded

    fun publicKey(privateKey: ByteArray): ByteArray =
        X25519PrivateKeyParameters(privateKey).generatePublicKey().encoded

    /** One direction of an encrypted channel. */
    class Cipher(key: ByteArray) {
        private val key = KeyParameter(key)
        private var counter = 0L

        fun encrypt(plaintext: ByteArray, authenticating: ByteArray = ByteArray(0)): ByteArray =
            process(true, plaintext, authenticating)

        /** Throws if the message was forged, replayed or reordered. */
        fun decrypt(message: ByteArray, authenticating: ByteArray = ByteArray(0)): ByteArray {
            if (message.size < TAG_SIZE) throw ProtocolException("message too short")
            return process(false, message, authenticating)
        }

        private fun process(
            encrypting: Boolean, input: ByteArray, authenticating: ByteArray,
        ): ByteArray {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0).putLong(counter++).array()
            val cipher = ChaCha20Poly1305()
            cipher.init(encrypting, AEADParameters(key, TAG_SIZE * 8, nonce, authenticating))
            val output = ByteArray(cipher.getOutputSize(input.size))
            try {
                val length = cipher.processBytes(input, 0, input.size, output, 0)
                cipher.doFinal(output, length)
            } catch (error: InvalidCipherTextException) {
                throw ProtocolException("decryption failed", error)
            }
            return output
        }
    }

    class Result(val message: ByteArray, val sending: Cipher, val receiving: Cipher)

    /** [ephemeralKey] is for test vectors only. */
    class Handshake(
        private val phoneKey: ByteArray,
        private val houseKey: ByteArray,
        private val ephemeralKey: ByteArray = newPrivateKey(),
    ) {
        private var chainingKey = protocolName
        private var hash = protocolName
        private var cipher: Cipher? = null

        init {
            mixHash(prologue)
            mixHash(houseKey)
        }

        /** Message 1: e, es */
        fun start(): ByteArray {
            val ephemeral = publicKey(ephemeralKey)
            mixHash(ephemeral)
            mixKey(ephemeralKey, houseKey)
            return ephemeral + encrypt(ByteArray(0))
        }

        /**
         * Reads message 2 (e, ee) and returns message 3 (s, se) and the ciphers.
         * Throws if the other side does not hold the house's private key.
         */
        fun finish(message: ByteArray, payload: ByteArray): Result {
            if (message.size < KEY_SIZE + TAG_SIZE) throw ProtocolException("message too short")
            val remote = message.copyOf(KEY_SIZE)
            mixHash(remote)
            mixKey(ephemeralKey, remote)
            decrypt(message.copyOfRange(KEY_SIZE, message.size))

            val key = encrypt(publicKey(phoneKey))
            mixKey(phoneKey, remote)
            val reply = key + encrypt(payload)
            val (first, second) = hkdf(chainingKey, ByteArray(0))
            return Result(reply, Cipher(first), Cipher(second))
        }

        private fun mixHash(data: ByteArray) {
            hash = MessageDigest.getInstance("SHA-256").digest(hash + data)
        }

        private fun mixKey(privateKey: ByteArray, publicKey: ByteArray) {
            val shared = ByteArray(KEY_SIZE)
            try {
                X25519PrivateKeyParameters(privateKey)
                    .generateSecret(X25519PublicKeyParameters(publicKey), shared, 0)
            } catch (error: IllegalStateException) {
                throw ProtocolException("invalid public key", error)
            }
            val (next, key) = hkdf(chainingKey, shared)
            chainingKey = next
            cipher = Cipher(key)
        }

        private fun encrypt(plaintext: ByteArray): ByteArray =
            checkNotNull(cipher).encrypt(plaintext, hash).also(::mixHash)

        private fun decrypt(ciphertext: ByteArray): ByteArray =
            checkNotNull(cipher).decrypt(ciphertext, hash).also { mixHash(ciphertext) }
    }

    private fun hkdf(chainingKey: ByteArray, material: ByteArray): Pair<ByteArray, ByteArray> {
        val temporary = hmacSha256(chainingKey, material)
        val first = hmacSha256(temporary, byteArrayOf(1))
        return first to hmacSha256(temporary, first + 2)
    }
}

fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }
