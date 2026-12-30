package ai.strawberry.store

import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.settings.KeyProvider
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultStoreTest {

    private lateinit var prefs: SharedPreferences
    private var now = 1_000L

    @Before
    fun setUp() {
        prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("vault_store_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        now = 1_000L
    }

    private fun store() = VaultStore(prefs, FakeKeyProvider()) { now }

    @Test
    fun `add round trips exactly as given`() {
        val vault = store()
        val password = " p@ss phrase "

        val entry = vault.add(
            " GitHub ",
            " octo@example.com ",
            password,
            listOf("github.com", "GitHub.com", "github.com"),
        )

        assertEquals("GitHub", entry.serviceName)
        assertEquals(" octo@example.com ", entry.username)
        assertEquals(listOf("github.com", "GitHub.com", "github.com"), entry.allowedHosts)
        assertEquals(1_000L, entry.createdAt)
        assertEquals(1_000L, entry.updatedAt)
        assertEquals(password, vault.decryptPassword(entry.id))
        assertEquals(entry, vault.findByServiceName(" github "))
        assertNull(vault.findByServiceName("gitlab"))
    }

    @Test
    fun `plaintext password never reaches prefs or the metadata entry`() {
        val vault = store()
        val password = "correct horse battery staple!"

        val entry = vault.add("Example", "user@example.com", password, emptyList())

        assertFalse(prefs.all.values.toString().contains(password))
        assertTrue(prefs.all.values.toString().contains("passwordCiphertext"))
        assertFalse(entry.toString().contains(password))
    }

    @Test
    fun `duplicate and blank service names are rejected`() {
        val vault = store()
        vault.add("GitHub", "a@example.com", "pw-one", emptyList())
        val other = vault.add("GitLab", "b@example.com", "pw-two", emptyList())

        assertThrows(IllegalArgumentException::class.java) {
            vault.add(" github ", "c@example.com", "pw-three", emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            vault.add("   ", "c@example.com", "pw-three", emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            vault.update(other.id, "GITHUB", "b@example.com", emptyList())
        }
        assertEquals(2, vault.entries().size)
    }

    @Test
    fun `tampered ciphertext decrypts to null`() {
        val vault = store()
        val entry = vault.add("Example", "user@example.com", "pw-secret", emptyList())

        val array = JSONArray(prefs.getString("entries", null))
        val item = array.getJSONObject(0)
        val blob = Base64.decode(item.getString("passwordCiphertext"), Base64.NO_WRAP)
        blob[blob.lastIndex] = (blob[blob.lastIndex].toInt() xor 1).toByte()
        item.put("passwordCiphertext", Base64.encodeToString(blob, Base64.NO_WRAP))
        prefs.edit().putString("entries", array.toString()).commit()

        assertNull(store().decryptPassword(entry.id))
        assertEquals(listOf("Example"), store().entries().map { it.serviceName })
    }

    @Test
    fun `update keeps the password when blank and replaces it when given`() {
        val vault = store()
        val entry = vault.add("Example", "old@example.com", "old pw", listOf("example.com"))

        now = 2_000L
        val kept = vault.update(entry.id, "Example", "new@example.com", emptyList(), newPassword = "")
        assertEquals("old pw", vault.decryptPassword(entry.id))
        assertEquals(1_000L, kept.createdAt)
        assertEquals(2_000L, kept.updatedAt)
        assertEquals("new@example.com", kept.username)

        now = 3_000L
        vault.update(entry.id, "Example", "new@example.com", emptyList(), newPassword = "new pw")
        assertEquals("new pw", vault.decryptPassword(entry.id))

        assertThrows(IllegalArgumentException::class.java) {
            vault.update(999L, "Example", "new@example.com", emptyList())
        }
    }

    @Test
    fun `delete removes an entry exactly once`() {
        val vault = store()
        val entry = vault.add("Example", "user@example.com", "pw", emptyList())

        assertTrue(vault.delete(entry.id))
        assertNull(vault.decryptPassword(entry.id))
        assertTrue(vault.entries().isEmpty())
        assertFalse(vault.delete(entry.id))
    }

    @Test
    fun `hosts match exactly and addAllowedHost stores verbatim`() {
        val vault = store()
        val entry = vault.add("Example", "user@example.com", "pw", listOf("portal.uni.edu"))

        assertTrue(vault.isHostAllowed(entry, "portal.uni.edu"))
        assertFalse(vault.isHostAllowed(entry, "sub.portal.uni.edu"))
        assertFalse(vault.isHostAllowed(entry, "PORTAL.UNI.EDU"))
        assertFalse(vault.isHostAllowed(entry, "portal.uni.edu "))
        assertFalse(vault.isHostAllowed(entry, "uni.edu"))

        now = 2_000L
        val updated = vault.addAllowedHost(entry.id, "sso.uni.edu")!!
        assertEquals(listOf("portal.uni.edu", "sso.uni.edu"), updated.allowedHosts)
        assertEquals(2_000L, updated.updatedAt)

        now = 3_000L
        val unchanged = vault.addAllowedHost(entry.id, "sso.uni.edu")!!
        assertEquals(updated, unchanged)

        assertNull(vault.addAllowedHost(999L, "sso.uni.edu"))
    }

    @Test
    fun `wrong key decrypts to null`() {
        val vault = store()
        val entry = vault.add("Example", "user@example.com", "pw-secret", emptyList())
        val wrongKeys = object : KeyProvider {
            override fun key(): SecretKey = SecretKeySpec(ByteArray(16) { 9 }, "AES")
        }
        val wrong = VaultStore(prefs, wrongKeys) { now }

        assertEquals("pw-secret", vault.decryptPassword(entry.id))
        assertNull(wrong.decryptPassword(entry.id))
        assertEquals("Example", wrong.entries().single().serviceName)
    }

    @Test
    fun `unparseable blob is quarantined and the vault recovers`() {
        val vault = store()
        vault.add("Example", "user@example.com", "pw-secret", emptyList())
        prefs.edit().putString("entries", "{not json").commit()

        assertTrue(store().entries().isEmpty())
        assertEquals("{not json", prefs.getString("entries_corrupt", null))
        assertNull(prefs.getString("entries", null))

        val fresh = store().add("Fresh", "user@example.com", "pw-fresh", emptyList())
        assertEquals("pw-fresh", store().decryptPassword(fresh.id))

        prefs.edit().putString("entries", "garbage again").commit()
        store().entries()
        assertEquals("{not json", prefs.getString("entries_corrupt", null))
    }

    @Test
    fun `fuzz random passwords round trip through update`() {
        val random = Random(42)
        val tokens = listOf(
            "a", "Z", "0", " ", "@", "!", "\"", "'", "\\", "\n", "\t",
            "é", "漢", "🔑", "é",
        )
        val vault = store()
        val entry = vault.add("Fuzz", "user", "seed pw", emptyList())

        repeat(200) {
            // Length 1+: an empty update password means keep-existing by spec, so the
            // empty case is pinned on the add path below instead.
            val password = buildString {
                repeat(random.nextInt(1, 65)) { append(tokens[random.nextInt(tokens.size)]) }
            }
            vault.update(entry.id, "Fuzz", "user", emptyList(), newPassword = password)
            assertEquals(password, vault.decryptPassword(entry.id))
        }

        val emptyAdded = vault.add("EmptyPw", "user", "", emptyList())
        assertEquals("", vault.decryptPassword(emptyAdded.id))

        val long = "x".repeat(5_000)
        vault.update(entry.id, "Fuzz", "user", emptyList(), newPassword = long)
        assertEquals(long, vault.decryptPassword(entry.id))
    }

    @Test
    fun `fuzz corrupted blobs never throw and never fabricate a secret`() {
        val vault = store()
        vault.add("Alpha", "a@example.com", "pw-alpha", listOf("alpha.example"))
        vault.add("Beta", "b@example.com", "pw-beta", listOf("beta.example"))
        val valid = prefs.getString("entries", null)!!
        val random = Random(1234)

        repeat(200) {
            prefs.edit().putString("entries", mutate(valid, random)).commit()
            val loaded = store()
            loaded.entries().forEach { entry ->
                val decrypted = loaded.decryptPassword(entry.id)
                assertTrue(decrypted == null || decrypted == "pw-alpha" || decrypted == "pw-beta")
            }
        }

        assertTrue(prefs.contains("entries_corrupt"))
        val recovered = store().add("Recovered", "r@example.com", "pw-recovered", emptyList())
        assertEquals("pw-recovered", store().decryptPassword(recovered.id))
    }

    private fun mutate(source: String, random: Random): String {
        val chars = source.toCharArray()
        repeat(random.nextInt(1, 6)) {
            val index = random.nextInt(chars.size)
            chars[index] = when (random.nextInt(3)) {
                0 -> (32 + random.nextInt(95)).toChar()
                1 -> chars[random.nextInt(chars.size)]
                else -> if (index + 1 < chars.size) chars[index + 1] else chars[index]
            }
        }
        val mutated = String(chars)
        return when (random.nextInt(4)) {
            0 -> mutated.substring(0, random.nextInt(mutated.length))
            1 -> mutated + "garbage"
            else -> mutated
        }
    }

    @Test
    fun `fuzz operation sequence matches a model`() {
        val random = Random(7)
        val vault = store()
        val services = listOf(
            "Alpha", " alpha ", "ALPHA", "Beta", "beta ", "GAMMA", "Delta", "epsilon", "   ",
        )
        val unknownId = 999_999L

        data class Expected(
            val id: Long,
            val serviceName: String,
            val username: String,
            val password: String,
            val hosts: List<String>,
        )

        val byService = linkedMapOf<String, Expected>()
        val serviceById = mutableMapOf<Long, String>()

        fun normalize(name: String) = name.trim().lowercase()

        fun verify() {
            val entries = vault.entries()
            assertEquals(byService.size, entries.size)
            byService.values.forEach { expected ->
                val found = vault.findByServiceName(expected.serviceName)
                assertEquals(expected.id, found!!.id)
                assertEquals(expected.serviceName, found.serviceName)
                assertEquals(expected.username, found.username)
                assertEquals(expected.hosts, found.allowedHosts)
                assertEquals(expected.password, vault.decryptPassword(expected.id))
                expected.hosts.forEach { assertTrue(vault.isHostAllowed(found, it)) }
                assertFalse(vault.isHostAllowed(found, "nope.example"))
            }
        }

        fun pickId(): Long =
            if (serviceById.isNotEmpty() && random.nextBoolean()) {
                serviceById.keys.random(random)
            } else {
                unknownId
            }

        repeat(300) { step ->
            when (random.nextInt(4)) {
                0 -> {
                    val attempt = services.random(random)
                    val key = normalize(attempt)
                    val username = "user$step"
                    val password = "pw$step"
                    val hosts = listOf("h$step.example")
                    if (attempt.isBlank() || key in byService) {
                        assertThrows(IllegalArgumentException::class.java) {
                            vault.add(attempt, username, password, hosts)
                        }
                    } else {
                        val added = vault.add(attempt, username, password, hosts)
                        byService[key] = Expected(added.id, attempt.trim(), username, password, hosts)
                        serviceById[added.id] = key
                    }
                }
                1 -> {
                    val id = pickId()
                    val attempt = services.random(random)
                    val key = normalize(attempt)
                    val username = "upd$step"
                    val newPassword = listOf(null, "", "pw-updated-$step")[random.nextInt(3)]
                    val hosts = listOf("u$step.example")
                    val ownKey = serviceById[id]
                    if (ownKey == null || attempt.isBlank() || (key in byService && key != ownKey)) {
                        assertThrows(IllegalArgumentException::class.java) {
                            vault.update(id, attempt, username, hosts, newPassword = newPassword)
                        }
                    } else {
                        val current = byService.getValue(ownKey)
                        val updated = vault.update(id, attempt, username, hosts, newPassword = newPassword)
                        val expected = Expected(
                            id = id,
                            serviceName = attempt.trim(),
                            username = username,
                            password = if (newPassword.isNullOrEmpty()) current.password else newPassword,
                            hosts = hosts,
                        )
                        byService.remove(ownKey)
                        byService[key] = expected
                        serviceById[id] = key
                        assertEquals(expected.hosts, updated.allowedHosts)
                    }
                }
                2 -> {
                    val id = pickId()
                    val existed = serviceById.containsKey(id)
                    assertEquals(existed, vault.delete(id))
                    if (existed) {
                        val key = serviceById.remove(id)!!
                        byService.remove(key)
                    }
                }
                else -> {
                    val id = pickId()
                    val host = "host$step.example"
                    val key = serviceById[id]
                    val result = vault.addAllowedHost(id, host)
                    if (key == null) {
                        assertNull(result)
                    } else {
                        val current = byService.getValue(key)
                        val expectedHosts =
                            if (host in current.hosts) current.hosts else current.hosts + host
                        assertEquals(expectedHosts, result!!.allowedHosts)
                        byService[key] = current.copy(hosts = expectedHosts)
                    }
                }
            }
            verify()
        }
    }
}
