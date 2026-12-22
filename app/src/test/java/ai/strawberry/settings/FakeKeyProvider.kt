package ai.strawberry.settings

import java.security.Key
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Deterministic AES key for Robolectric tests so SecurePrefs round-trips without Android Keystore. */
class FakeKeyProvider : KeyProvider {
    private val key: SecretKey = SecretKeySpec(ByteArray(16) { 7 }, "AES")
    override fun key(): SecretKey = key
    fun keyAlias(): Key = key
}
