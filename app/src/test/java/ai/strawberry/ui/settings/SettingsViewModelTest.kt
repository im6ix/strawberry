package ai.strawberry.ui.settings

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.settings.KeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.ThemeMode
import android.content.Context
import android.content.SharedPreferences
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsViewModelTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val prefs get(): SharedPreferences =
        app.getSharedPreferences("strawberry", Context.MODE_PRIVATE)

    private val keys = object : KeyProvider {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun key(): SecretKey = key
    }

    private lateinit var store: ChatStore
    private lateinit var secure: SecurePrefs

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        store = ChatStore(app)
        store.clearAll()
        secure = SecurePrefs(prefs, keys)
        ModelCatalog.update(listOf(ModelInfo("seed-model", "Seed Model", 128_000, false)))
    }

    @After
    fun tearDown() {
        scope.cancel()
        ModelCatalog.clear()
    }

    private fun viewModel() = SettingsViewModel(prefs, secure, store, scope, app)

    @Test
    fun `api key presence flips when a key is saved`() {
        val vm = viewModel()
        assertFalse(vm.hasApiKey.value)

        vm.saveApiKey("sk-go-123")

        assertTrue(vm.hasApiKey.value)
        assertEquals("sk-go-123", secure.apiKey())
    }

    @Test
    fun `display name and default model round trip through prefs`() {
        val vm = viewModel()
        assertEquals("", vm.displayName.value)
        assertEquals("seed-model", vm.defaultModelId.value)

        vm.setDisplayName("Ada")
        vm.setDefaultModel("kimi-k3")

        assertEquals("Ada", vm.displayName.value)
        assertEquals("Ada", prefs.getString("display_name", null))
        assertEquals("kimi-k3", vm.defaultModelId.value)
        assertEquals("kimi-k3", prefs.getString("default_model", null))
    }

    @Test
    fun `theme mode defaults dark and persists`() {
        val vm = viewModel()
        assertEquals(ThemeMode.Dark, vm.themeMode.value)

        vm.setThemeMode(ThemeMode.Light)

        assertEquals(ThemeMode.Light, vm.themeMode.value)
        assertEquals("Light", prefs.getString("theme_mode", null))
        assertEquals(ThemeMode.Light, viewModel().themeMode.value)
    }

    @Test
    fun `unknown stored theme mode falls back to dark`() {
        prefs.edit().putString("theme_mode", "sepia").commit()

        assertEquals(ThemeMode.Dark, viewModel().themeMode.value)
    }

    @Test
    fun `chat count reflects stored chats`() {
        repeat(2) {
            val chat = store.newChat()
            store.saveMessage(chat, "user", "Question $it")
        }
        val vm = viewModel()

        assertEquals(2, vm.chatCount.value)
    }

    @Test
    fun `clear history empties the store and the count`() {
        repeat(2) {
            val chat = store.newChat()
            store.saveMessage(chat, "user", "Question $it")
        }
        val vm = viewModel()
        assertEquals(2, vm.chatCount.value)

        vm.clearHistory()

        assertTrue(store.summaries().isEmpty())
        assertEquals(0, vm.chatCount.value)
    }

    @Test
    fun `saving a key and clearing history invoke integration callbacks`() {
        var keySaved = 0
        var historyCleared = 0
        val vm = SettingsViewModel(
            prefs, secure, store, scope, app,
            onApiKeySaved = { keySaved++ },
            onHistoryCleared = { historyCleared++ },
        )

        vm.saveApiKey("sk-live")
        vm.clearHistory()

        assertEquals(1, keySaved)
        assertEquals(1, historyCleared)
    }

    @Test
    fun `history clear cancels schedules before clearing chat rows`() {
        val chat = store.newChat()
        store.saveMessage(chat, "user", "still present during callback")
        var hadChatDuringCallback = false
        val vm = SettingsViewModel(
            prefs, secure, store, scope, app,
            onHistoryCleared = { hadChatDuringCallback = store.summaries().isNotEmpty() },
        )

        vm.clearHistory()

        assertTrue(hadChatDuringCallback)
        assertTrue(store.summaries().isEmpty())
    }

    @Test
    fun `clear history removes copied images`() {
        val dir = File(app.filesDir, "attachments").apply { mkdirs() }
        val image = File(dir, "img-${System.nanoTime()}.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val chat = store.newChat()
        store.saveMessage(chat, "user", "with image", image.absolutePath, "image/jpeg")
        val vm = viewModel()

        vm.clearHistory()

        assertFalse(image.exists())
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `clear history preserves agents and recreates their empty main threads`() {
        val agents = AgentStore(app)
        val helper = agents.create("University", "Checks the portal.", "Check daily.")
        val oldMain = store.mainThread(helper.id)
        store.saveMessage(oldMain.id, "user", "Check the portal")
        store.saveAgentMessage(oldMain.id, helper.id, "assistant", "All quiet.")
        val vm = viewModel()

        vm.clearHistory()

        assertTrue(store.summaries().isEmpty())
        val preserved = agents.get(helper.id)
        assertTrue(preserved != null)
        val freshMain = store.mainThread(helper.id)
        assertFalse(freshMain.id == oldMain.id)
        assertTrue(freshMain.isMain)
        assertTrue(store.messages(freshMain.id).isEmpty())
    }
}
