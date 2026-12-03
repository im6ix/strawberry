package ai.strawberry.settings

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SecurePrefsTest {

    private val keys = object : KeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun key(): SecretKey = key
    }

    private fun prefs(): SharedPreferences =
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("secure_prefs_test", Context.MODE_PRIVATE)

    @Test
    fun `api key round trips`() {
        val secure = SecurePrefs(prefs(), keys)

        secure.saveApiKey("sk-go-123")

        assertEquals("sk-go-123", secure.apiKey())
    }

    @Test
    fun `missing api key returns null`() {
        assertNull(SecurePrefs(prefs(), keys).apiKey())
    }

    @Test
    fun `tampered blob returns null`() {
        val prefs = prefs()
        val secure = SecurePrefs(prefs, keys)
        secure.saveApiKey("sk-go-123")

        val storedKey = prefs.all.keys.single()
        val encoded = prefs.all.getValue(storedKey) as String
        val blob = android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)
        blob[blob.lastIndex] = (blob[blob.lastIndex].toInt() xor 1).toByte()
        prefs.edit()
            .putString(storedKey, android.util.Base64.encodeToString(blob, android.util.Base64.NO_WRAP))
            .commit()

        assertNull(secure.apiKey())
    }
}
