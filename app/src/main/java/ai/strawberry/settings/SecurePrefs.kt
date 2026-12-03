package ai.strawberry.settings

import android.content.SharedPreferences
import android.util.Base64
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** Stores the API key encrypted with AES/GCM as base64 `[iv || ciphertext]`. */
class SecurePrefs(
    private val prefs: SharedPreferences,
    private val keys: KeyProvider,
) {
    fun saveApiKey(k: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keys.key())
        val ciphertext = cipher.doFinal(k.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY, Base64.encodeToString(cipher.iv + ciphertext, Base64.NO_WRAP))
            .apply()
    }

    fun apiKey(): String? {
        val encoded = prefs.getString(KEY, null) ?: return null
        return try {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            require(blob.size > IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                keys.key(),
                GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES),
            )
            String(cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val KEY = "api_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
