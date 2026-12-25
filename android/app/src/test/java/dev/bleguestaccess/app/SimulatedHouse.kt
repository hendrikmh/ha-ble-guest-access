package dev.bleguestaccess.app

import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/** The house's side of the protocol, as far as the tests need it. */
class SimulatedHouse {
    private val key = Noise.newPrivateKey()
    val publicKey = Noise.publicKey(key)
    val qrCode = "BLEGUEST1:" +
        Base64.getUrlEncoder().encodeToString(publicKey + ByteArray(16) { 7 })

    fun connect() = Connection()

    /** One connection, from the first message of the phone on. */
    inner class Connection {
        private val ephemeral = Noise.newPrivateKey()
        private var chainingKey = "Noise_XK_25519_ChaChaPoly_SHA256".toByteArray()
        private var hash = chainingKey
        private var cipher: Noise.Cipher? = null
        private lateinit var sending: Noise.Cipher
        private lateinit var receiving: Noise.Cipher
        lateinit var hello: JsonObject

        init {
            mixHash("ble-guest-access/1".toByteArray())
            mixHash(publicKey)
        }

        private lateinit var phoneEphemeral: ByteArray

        /** Reads message 1 and returns message 2. */
        fun answer(message: ByteArray): ByteArray {
            phoneEphemeral = message.copyOf(32)
            mixHash(phoneEphemeral)
            mixKey(key, phoneEphemeral)
            read(message.copyOfRange(32, message.size))
            val public = Noise.publicKey(ephemeral)
            mixHash(public)
            mixKey(ephemeral, phoneEphemeral)
            return public + cipher!!.encrypt(ByteArray(0), hash).also(::mixHash)
        }

        /** Reads message 3. */
        fun finish(message: ByteArray) {
            val phone = read(message.copyOf(48))
            mixKey(ephemeral, phone)
            hello = parse(read(message.copyOfRange(48, message.size)))
            val (first, second) = hkdf(ByteArray(0))
            receiving = Noise.Cipher(first)
            sending = Noise.Cipher(second)
        }

        fun encrypt(json: String) = sending.encrypt(json.toByteArray())

        fun decrypt(message: ByteArray) = parse(receiving.decrypt(message))

        private fun parse(data: ByteArray) =
            Json.parseToJsonElement(data.decodeToString()).jsonObject

        private fun read(ciphertext: ByteArray) =
            cipher!!.decrypt(ciphertext, hash).also { mixHash(ciphertext) }

        private fun mixHash(data: ByteArray) {
            hash = MessageDigest.getInstance("SHA-256").digest(hash + data)
        }

        private fun mixKey(private: ByteArray, public: ByteArray) {
            val shared = ByteArray(32)
            X25519PrivateKeyParameters(private)
                .generateSecret(X25519PublicKeyParameters(public), shared, 0)
            val (next, key) = hkdf(shared)
            chainingKey = next
            cipher = Noise.Cipher(key)
        }

        private fun hkdf(material: ByteArray): Pair<ByteArray, ByteArray> {
            val temporary = hmacSha256(chainingKey, material)
            val first = hmacSha256(temporary, byteArrayOf(1))
            return first to hmacSha256(temporary, first + 2)
        }
    }
}

fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
