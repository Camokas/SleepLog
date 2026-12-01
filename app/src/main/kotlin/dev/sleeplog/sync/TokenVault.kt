package dev.sleeplog.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where the Dropbox keys are kept. They never go into the database, exports or backups. */
interface TokenVault {
    /** Null when nothing is stored or it can no longer be read. */
    fun read(): String?
    fun write(value: String)
    fun clear()
}

/**
 * A file in the no-backup directory, encrypted with an AES key that lives in the Android
 * Keystore and cannot leave this phone.
 */
class KeystoreVault(private val file: File) : TokenVault {

    override fun read(): String? = try {
        if (!file.isFile) {
            null
        } else {
            val bytes = file.readBytes()
            val ivLength = bytes[0].toInt()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 1, ivLength))
            String(cipher.doFinal(bytes, 1 + ivLength, bytes.size - 1 - ivLength), Charsets.UTF_8)
        }
    } catch (e: Exception) {
        // A damaged file or a lost key only means signing in again.
        null
    }

    override fun write(value: String) {
        try {
            writeOnce(value)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // Some phones damage Keystore keys; a fresh key only costs a new sign-in.
            KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(ALIAS)
            writeOnce(value)
        }
    }

    private fun writeOnce(value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val parent = file.parentFile ?: throw IOException("нет папки для ключей")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("не удалось создать $parent")
        val tmp = File(parent, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(cipher.iv.size)
            out.write(cipher.iv)
            out.write(encrypted)
            out.flush()
            out.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun clear() {
        if (file.exists() && !file.delete()) throw IOException("не удалось удалить ключи")
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "sleeplog.dropbox"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
