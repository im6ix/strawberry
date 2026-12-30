package ai.strawberry.store

import ai.strawberry.settings.KeyProvider
import android.content.SharedPreferences
import android.util.Base64
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Caller-visible vault entry. Carries no password material in any form. */
data class VaultEntry(
    val id: Long,
    val serviceName: String,
    val username: String,
    val allowedHosts: List<String>,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * Encrypted credential vault: metadata plus AES-GCM password ciphertext as one JSON
 * blob in app-private prefs. Plaintext passwords are never written to disk, and the
 * production key comes from a dedicated keystore alias (see KeystoreKeyProvider).
 */
class VaultStore(
    private val prefs: SharedPreferences,
    private val keys: KeyProvider,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private data class StoredEntry(
        val id: Long,
        val serviceName: String,
        val username: String,
        val passwordCiphertext: String,
        val allowedHosts: List<String>,
        val createdAt: Long,
        val updatedAt: Long,
    ) {
        fun metadata(): VaultEntry =
            VaultEntry(id, serviceName, username, allowedHosts, createdAt, updatedAt)
    }

    @Synchronized
    fun entries(): List<VaultEntry> = load().map { it.metadata() }

    @Synchronized
    fun findByServiceName(serviceName: String): VaultEntry? {
        val wanted = normalize(serviceName)
        return load().firstOrNull { normalize(it.serviceName) == wanted }?.metadata()
    }

    @Synchronized
    fun add(
        serviceName: String,
        username: String,
        password: String,
        allowedHosts: List<String>,
    ): VaultEntry {
        val stored = load()
        val trimmed = serviceName.trim()
        require(trimmed.isNotEmpty()) { "service name must not be blank" }
        require(stored.none { normalize(it.serviceName) == normalize(trimmed) }) {
            "a vault entry with this service name already exists"
        }
        val timestamp = now()
        val entry = StoredEntry(
            id = (stored.maxOfOrNull { it.id } ?: 0L) + 1,
            serviceName = trimmed,
            username = username,
            passwordCiphertext = encrypt(password),
            allowedHosts = allowedHosts.toList(),
            createdAt = timestamp,
            updatedAt = timestamp,
        )
        save(stored + entry)
        return entry.metadata()
    }

    /**
     * Replaces an entry's fields. A null or empty [newPassword] keeps the existing
     * ciphertext; a non-empty one is re-encrypted with a fresh IV. Unknown ids, blank
     * service names, and collisions with other entries are rejected with require errors.
     */
    @Synchronized
    fun update(
        id: Long,
        serviceName: String,
        username: String,
        allowedHosts: List<String>,
        newPassword: String? = null,
    ): VaultEntry {
        val stored = load()
        val index = stored.indexOfFirst { it.id == id }
        require(index >= 0) { "vault entry not found" }
        val trimmed = serviceName.trim()
        require(trimmed.isNotEmpty()) { "service name must not be blank" }
        require(stored.none { it.id != id && normalize(it.serviceName) == normalize(trimmed) }) {
            "a vault entry with this service name already exists"
        }
        val existing = stored[index]
        val updated = existing.copy(
            serviceName = trimmed,
            username = username,
            passwordCiphertext = if (newPassword.isNullOrEmpty()) {
                existing.passwordCiphertext
            } else {
                encrypt(newPassword)
            },
            allowedHosts = allowedHosts.toList(),
            updatedAt = now(),
        )
        save(stored.toMutableList().apply { this[index] = updated })
        return updated.metadata()
    }

    /** Removes an entry by id, returning true when one was actually removed. */
    @Synchronized
    fun delete(id: Long): Boolean {
        val stored = load()
        if (stored.none { it.id == id }) return false
        save(stored.filterNot { it.id == id })
        return true
    }

    /**
     * Adds one exact host to an entry's allowed list, stored exactly as given. Returns
     * the updated entry, the unchanged entry when the host is already allowed, or null
     * when the id is unknown.
     */
    @Synchronized
    fun addAllowedHost(id: Long, host: String): VaultEntry? {
        val stored = load()
        val index = stored.indexOfFirst { it.id == id }
        if (index < 0) return null
        val existing = stored[index]
        if (host in existing.allowedHosts) return existing.metadata()
        val updated = existing.copy(
            allowedHosts = existing.allowedHosts + host,
            updatedAt = now(),
        )
        save(stored.toMutableList().apply { this[index] = updated })
        return updated.metadata()
    }

    /** Exact host match only: no normalization, no wildcards, no subdomains. */
    fun isHostAllowed(entry: VaultEntry, host: String): Boolean =
        entry.allowedHosts.contains(host)

    /**
     * The only way plaintext leaves the store. Null when the entry is missing or its
     * ciphertext fails to decrypt (tampered data, wrong key), with no detail leaked.
     */
    @Synchronized
    fun decryptPassword(id: Long): String? {
        val stored = load().firstOrNull { it.id == id } ?: return null
        return decrypt(stored.passwordCiphertext)
    }

    private fun normalize(serviceName: String): String = serviceName.trim().lowercase()

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keys.key())
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String? =
        try {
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

    private fun load(): List<StoredEntry> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: run {
            quarantine(raw)
            return emptyList()
        }
        val seenIds = mutableSetOf<Long>()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (!item.has("id") || !item.has("serviceName") || !item.has("passwordCiphertext")) {
                    continue
                }
                val serviceName = item.optString("serviceName")
                if (serviceName.isBlank()) continue
                val id = item.optLong("id")
                if (!seenIds.add(id)) continue
                add(
                    StoredEntry(
                        id = id,
                        serviceName = serviceName,
                        username = item.optString("username"),
                        passwordCiphertext = item.optString("passwordCiphertext"),
                        allowedHosts = item.optJSONArray("allowedHosts")?.let { hosts ->
                            (0 until hosts.length()).mapNotNull { hosts.opt(it) as? String }
                        } ?: emptyList(),
                        createdAt = item.optLong("createdAt"),
                        updatedAt = item.optLong("updatedAt"),
                    ),
                )
            }
        }
    }

    /**
     * Parks an unparseable blob under [CORRUPT_KEY] (first corruption only, so later
     * ones never overwrite it) and removes the main key, so the vault loads empty
     * and the next save starts fresh without destroying the original bytes.
     */
    private fun quarantine(raw: String) {
        val edit = prefs.edit().remove(KEY)
        if (!prefs.contains(CORRUPT_KEY)) edit.putString(CORRUPT_KEY, raw)
        edit.apply()
    }

    private fun save(entries: List<StoredEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("serviceName", entry.serviceName)
                    .put("username", entry.username)
                    .put("passwordCiphertext", entry.passwordCiphertext)
                    .put("allowedHosts", JSONArray(entry.allowedHosts))
                    .put("createdAt", entry.createdAt)
                    .put("updatedAt", entry.updatedAt),
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private companion object {
        const val KEY = "entries"
        const val CORRUPT_KEY = "entries_corrupt"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
