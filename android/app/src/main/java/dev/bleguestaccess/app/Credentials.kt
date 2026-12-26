package dev.bleguestaccess.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * What this device needs to prove its identity to one house. [invitation] is
 * the secret from the QR code, until the house has accepted it.
 */
class Credentials(val houseKey: ByteArray, val privateKey: ByteArray, val invitation: ByteArray?) {
    fun withoutInvitation() = Credentials(houseKey, privateKey, null)

    fun encode(): ByteArray = houseKey + privateKey + (invitation ?: ByteArray(0))

    companion object {
        private const val PREFIX = "BLEGUEST1:"
        private const val INVITATION_SIZE = 16

        /** Creates a new key for the scanned invitation, or returns null if it is none. */
        fun fromQrCode(text: String): Credentials? {
            if (!text.startsWith(PREFIX)) return null
            val data = try {
                Base64.getUrlDecoder().decode(text.removePrefix(PREFIX))
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (data.size != Noise.KEY_SIZE + INVITATION_SIZE) return null
            return Credentials(
                houseKey = data.copyOf(Noise.KEY_SIZE),
                privateKey = Noise.newPrivateKey(),
                invitation = data.copyOfRange(Noise.KEY_SIZE, data.size))
        }

        fun decode(data: ByteArray): Credentials? {
            val keys = 2 * Noise.KEY_SIZE
            if (data.size != keys && data.size != keys + INVITATION_SIZE) return null
            return Credentials(
                houseKey = data.copyOf(Noise.KEY_SIZE),
                privateKey = data.copyOfRange(Noise.KEY_SIZE, keys),
                invitation = data.copyOfRange(keys, data.size).takeIf { it.isNotEmpty() })
        }
    }
}

interface CredentialStore {
    fun load(): Credentials?

    /** Throws [IOException] or [GeneralSecurityException]. */
    fun save(credentials: Credentials)
    fun delete()
}

/**
 * Keeps the credentials in a file that only this device can read: the key that
 * encrypts it never leaves the Android keystore. The file is not backed up.
 */
class KeystoreCredentialStore(context: Context) : CredentialStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "credentials"))

    override fun load(): Credentials? = try {
        val data = file.readFully()
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(
            Cipher.DECRYPT_MODE, key() ?: throw GeneralSecurityException("no key"),
            GCMParameterSpec(TAG_BITS, data, 0, NONCE_SIZE))
        Credentials.decode(cipher.doFinal(data, NONCE_SIZE, data.size - NONCE_SIZE))
    } catch (_: IOException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        // The file is too short.
        null
    }

    override fun save(credentials: Credentials) {
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, key() ?: createKey())
        check(cipher.iv.size == NONCE_SIZE)
        val data = cipher.iv + cipher.doFinal(credentials.encode())
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }

    override fun delete() {
        file.delete()
        keystore().deleteEntry(ALIAS)
    }

    private fun keystore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun key() = keystore().getKey(ALIAS, null) as SecretKey?

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build())
            generateKey()
        }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "credentials"
        const val ALGORITHM = "AES/GCM/NoPadding"
        const val NONCE_SIZE = 12
        const val TAG_BITS = 128
    }
}
