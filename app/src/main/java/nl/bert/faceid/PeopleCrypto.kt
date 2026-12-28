package nl.bert.faceid

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object PeopleCrypto {
    private const val ALIAS = "nl.bert.faceid.people.v1"
    private const val IV_SIZE = 12
    private const val HEADER = 0x46494401 // FID, version 1

    @Synchronized
    fun deviceKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(ALIAS, null)?.let { return it as SecretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun seal(key: SecretKey, label: String, bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(label.toByteArray())
        check(cipher.iv.size == IV_SIZE)
        return cipher.iv + cipher.doFinal(bytes)
    }

    fun open(key: SecretKey, label: String, bytes: ByteArray): ByteArray {
        require(bytes.size >= IV_SIZE + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_SIZE))
        cipher.updateAAD(label.toByteArray())
        return cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
    }

    private fun backupKey(password: CharArray, salt: ByteArray): SecretKey {
        require(password.size >= 8 && password.any { !it.isWhitespace() })
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try {
                SecretKeySpec(raw, "AES")
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    // A fresh salt identifies one archive. Binding count and position to every record
    // detects truncation and reordering without buffering the entire archive in memory.
    fun export(output: OutputStream, password: CharArray, count: Int, record: (Int) -> ByteArray) {
        require(count in 1..MAX_PHOTOS)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val key = backupKey(password, salt)
        val data = DataOutputStream(output)
        data.writeInt(HEADER)
        data.write(salt)
        data.writeInt(count)
        repeat(count) { i ->
            val bytes = seal(key, "$HEADER:$count:$i", record(i))
            data.writeInt(bytes.size)
            data.write(bytes)
        }
        data.flush()
    }

    fun restore(input: InputStream, password: CharArray, accept: (ByteArray) -> Unit) {
        val data = DataInputStream(input)
        require(data.readInt() == HEADER)
        val key = backupKey(password, ByteArray(16).also { data.readFully(it) })
        val count = data.readInt()
        require(count in 1..MAX_PHOTOS)
        repeat(count) { i ->
            val size = data.readInt()
            require(size in 29..(MAX_PHOTO_BYTES + 512))
            val bytes = ByteArray(size).also { data.readFully(it) }
            accept(open(key, "$HEADER:$count:$i", bytes))
        }
        require(data.read() == -1)
    }

    const val MAX_PHOTOS = 10_000
    const val MAX_PHOTO_BYTES = 12 * 1024 * 1024
}
