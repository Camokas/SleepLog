package dev.sleeplog.sync

import dev.sleeplog.data.SaveFile
import org.json.JSONException
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A key derived from the password, together with what is needed to derive it again. */
class SyncKey(val salt: ByteArray, val iterations: Int, val key: ByteArray) {
    fun fits(envelope: Envelope): Boolean = iterations == envelope.iterations && salt.contentEquals(envelope.salt)

    fun encode(): JSONObject = JSONObject()
        .put("salt", base64(salt))
        .put("iterations", iterations)
        .put("key", base64(key))

    companion object {
        fun decode(o: JSONObject): SyncKey? = try {
            SyncKey(unbase64(o.getString("salt")), o.getInt("iterations"), unbase64(o.getString("key")))
        } catch (e: Exception) {
            null
        }
    }
}

/** The parts of an encrypted sync file. */
class Envelope(val iterations: Int, val salt: ByteArray, val nonce: ByteArray, val data: ByteArray)

/**
 * Encryption of the file kept in the cloud: AES-256-GCM with a key derived from the user's
 * password by PBKDF2-HMAC-SHA256. Only platform cryptography; nothing home-made.
 *
 * The result is still a small JSON document, so that it explains itself. Its header is
 * authenticated together with the data: changing any part of the file is detected.
 */
object SyncCrypto {
    const val ITERATIONS = 600_000
    const val MIN_PASSWORD = 8
    private const val VERSION = 2
    private const val CIPHER = "AES-256-GCM"
    private const val KDF = "PBKDF2-HMAC-SHA256"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val ACCEPTED_ITERATIONS = 100_000..5_000_000

    private val random = SecureRandom()

    fun newSalt(): ByteArray = ByteArray(16).also(random::nextBytes)

    /** Slow on purpose: takes about a second on a phone. */
    fun derive(password: String, salt: ByteArray, iterations: Int): SyncKey {
        // The same letters typed on different keyboards must give the same key.
        val chars = Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            SyncKey(salt, iterations, factory.generateSecret(spec).encoded)
        } finally {
            spec.clearPassword()
            chars.fill(' ')
        }
    }

    fun encrypt(plain: ByteArray, key: SyncKey): ByteArray {
        // A fresh random nonce for every file: it must never repeat under one key.
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(header(key.iterations, key.salt))
        val sealed = cipher.doFinal(plain)
        val text = "{\n" +
            "\"format\": \"${SaveFile.FORMAT}\",\n" +
            "\"version\": $VERSION,\n" +
            "\"cipher\": \"$CIPHER\",\n" +
            "\"kdf\": \"$KDF\",\n" +
            "\"iterations\": ${key.iterations},\n" +
            "\"salt\": \"${base64(key.salt)}\",\n" +
            "\"nonce\": \"${base64(nonce)}\",\n" +
            "\"data\": \"${base64(sealed)}\"\n" +
            "}\n"
        return text.toByteArray(Charsets.UTF_8)
    }

    /** Null if the key is wrong or the file was altered. */
    fun decrypt(envelope: Envelope, key: SyncKey): ByteArray? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.key, "AES"), GCMParameterSpec(128, envelope.nonce))
        cipher.updateAAD(header(envelope.iterations, envelope.salt))
        cipher.doFinal(envelope.data)
    } catch (e: GeneralSecurityException) {
        null
    }

    /**
     * The envelope of an encrypted file, or null if [bytes] is not one (a plain save file,
     * or something unreadable that the save file parser will report).
     */
    fun envelope(bytes: ByteArray): Envelope? {
        val root = try {
            JSONObject(String(bytes, Charsets.UTF_8).removePrefix("\uFEFF"))
        } catch (e: JSONException) {
            return null
        }
        if (!root.has("cipher")) return null
        fun broken(reason: String): Nothing =
            throw SyncException(SyncProblem.CLOUD_UNREADABLE, "зашифрованный файл в Dropbox не читается: $reason")
        if (root.optString("format") != SaveFile.FORMAT) broken("это не файл SleepLog")
        if (root.optInt("version") != VERSION || root.optString("cipher") != CIPHER || root.optString("kdf") != KDF) {
            broken("он создан другой версией приложения")
        }
        val iterations = root.optInt("iterations")
        // A tampered number must neither weaken the key nor freeze the phone.
        if (iterations !in ACCEPTED_ITERATIONS) broken("недопустимые параметры")
        return try {
            Envelope(
                iterations,
                unbase64(root.getString("salt")),
                unbase64(root.getString("nonce")),
                unbase64(root.getString("data")),
            ).also { if (it.salt.size < 16 || it.nonce.size != 12) broken("недопустимые параметры") }
        } catch (e: JSONException) {
            broken("он повреждён")
        } catch (e: IllegalArgumentException) {
            broken("он повреждён")
        }
    }

    private fun header(iterations: Int, salt: ByteArray): ByteArray =
        "${SaveFile.FORMAT}|$VERSION|$CIPHER|$KDF|$iterations|${base64(salt)}".toByteArray(Charsets.UTF_8)
}

private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

private fun unbase64(text: String): ByteArray = Base64.getDecoder().decode(text)
