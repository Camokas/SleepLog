package dev.sleeplog.sync

import android.content.SharedPreferences
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/** What the cloud file should look like, as chosen on this phone. */
enum class Encryption {
    OFF,
    /** Asked for (or the password is changing); the cloud file has not been rewritten yet. */
    ENABLING,
    ON,
    /** Being switched off; the cloud file may still be encrypted. */
    DISABLING;

    /** Anything written to the cloud must be encrypted. */
    val sealsUploads: Boolean get() = this == ENABLING || this == ON

    /** The cloud file still has to be rewritten, even if the records are the same. */
    val changing: Boolean get() = this == ENABLING || this == DISABLING
}

/**
 * Remembers the choice and the derived key, never the password.
 *
 * The two are kept apart on purpose: if the key is ever lost (damaged Keystore), the choice
 * survives, and the app asks for the password instead of quietly uploading readable data.
 */
class EncryptionStore(private val prefs: SharedPreferences, private val vault: TokenVault) {

    var mode: Encryption
        get() {
            val name = prefs.getString(KEY_MODE, null) ?: return Encryption.OFF
            // An unknown value errs on the side of encryption.
            return Encryption.entries.firstOrNull { it.name == name } ?: Encryption.ON
        }
        set(value) {
            // Written through to disk before anything relies on it.
            if (!prefs.edit().putString(KEY_MODE, value.name).commit()) {
                throw IOException("не удалось сохранить настройку шифрования")
            }
        }

    /** The key to write with. */
    val key: SyncKey? get() = read("current")

    /** While the password is changing: the key the cloud file may still be sealed with. */
    val previousKey: SyncKey? get() = read("previous")

    fun saveKeys(current: SyncKey, previous: SyncKey? = null) {
        val json = JSONObject().put("current", current.encode())
        if (previous != null) json.put("previous", previous.encode())
        vault.write(json.toString())
    }

    fun forgetKeys() = vault.clear()

    private fun read(name: String): SyncKey? {
        val text = vault.read() ?: return null
        return try {
            JSONObject(text).optJSONObject(name)?.let(SyncKey::decode)
        } catch (e: JSONException) {
            null
        }
    }

    private companion object {
        const val KEY_MODE = "encryption"
    }
}
