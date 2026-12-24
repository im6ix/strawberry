package ai.strawberry.ui.settings

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.settings.KeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class SettingsScreenTest {

    @get:Rule
    val compose = createComposeRule()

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
        ModelCatalog.update(
            listOf(
                ModelInfo("deepseek-v4.1-flash", "DeepSeek V4.1 Flash", 1_000_000, true),
                ModelInfo("kimi-k3", "Kimi K3", 1_048_576, true),
            ),
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        ModelCatalog.clear()
    }

    private fun viewModel() = SettingsViewModel(prefs, secure, store, scope, app)

    private fun content(vm: SettingsViewModel, onBack: () -> Unit = {}) {
        compose.setContent {
            StrawberryTheme {
                SettingsScreen(vm, onBack = onBack)
            }
        }
    }

    @Test
    fun `grouped settings sections render`() {
        prefs.edit().putString("display_name", "Six").commit()
        content(viewModel())

        compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.onNodeWithText("Six").assertIsDisplayed()
        compose.onNodeWithText("Local profile · on this device").assertIsDisplayed()
        compose.onNodeWithText("AGENT").assertIsDisplayed()
        compose.onNodeWithText("APPEARANCE").assertIsDisplayed()

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("STORAGE & PRIVACY"))
        compose.onNodeWithText("STORAGE & PRIVACY").assertIsDisplayed()
        compose.onNodeWithText("Berry & Cream").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("ABOUT"))
        compose.onNodeWithText("ABOUT").assertIsDisplayed()
        compose.onNodeWithText("0.1.9").assertIsDisplayed()

        compose.onNodeWithText("Open source licenses").performClick()
        compose.onNodeWithText("SIL Open Font License", substring = true).assertIsDisplayed()
    }

    @Test
    fun `stored api key renders masked and the editor toggles visibility`() {
        secure.saveApiKey("sk-live-secret")
        content(viewModel())

        compose.onNodeWithText("OpenCode Go API key").assertIsDisplayed()
        compose.onNodeWithText("••••••••••••••••").assertIsDisplayed()
        compose.onNodeWithText("sk-live-secret").assertDoesNotExist()

        compose.onNodeWithContentDescription("OpenCode Go API key").performClick()
        compose.onNodeWithContentDescription("API key").performTextInput("sk-new-key")
        compose.onNodeWithContentDescription("Show API key").performClick()
        compose.onNodeWithContentDescription("Hide API key").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()

        assertEquals("sk-new-key", secure.apiKey())
    }

    @Test
    fun `clear history is gated by the confirmation dialog`() {
        repeat(2) {
            val chat = store.newChat()
            store.saveMessage(chat, "user", "Question $it")
        }
        val vm = viewModel()
        content(vm)

        compose.onNodeWithText("2 conversations · stored locally").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("Clear chat history"))
        compose.onNodeWithText("Clear chat history").performClick()
        compose.onNodeWithText("Clear chat history?").assertIsDisplayed()
        compose.onNodeWithText("scheduled check", substring = true).assertIsDisplayed()
        assertEquals("nothing cleared before confirmation", 2, store.summaries().size)

        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("Clear chat history"))
        compose.onNodeWithText("Clear chat history").performClick()
        compose.onNodeWithText("Clear").performClick()

        assertTrue(store.summaries().isEmpty())
        compose.onNodeWithText("0 conversations · stored locally").assertIsDisplayed()
    }

    @Test
    fun `default model picker lists catalog names and saves a choice`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Default model: DeepSeek V4.1 Flash").performClick()
        compose.onNodeWithText("Kimi K3").assertIsDisplayed()
        compose.onNodeWithText("Kimi K3").performClick()

        assertEquals("kimi-k3", vm.defaultModelId.value)
        assertEquals("kimi-k3", prefs.getString("default_model", null))
        compose.onNodeWithContentDescription("Default model: Kimi K3").assertIsDisplayed()
    }

    @Test
    fun `default model menu updates when live discovery arrives`() {
        content(viewModel())

        compose.onNodeWithContentDescription("Default model: DeepSeek V4.1 Flash").performClick()
        ModelCatalog.update(listOf(ModelInfo("brand-new-model", "Brand New Model", 100_000, false)))
        compose.waitForIdle()

        compose.onNodeWithText("Brand New Model").assertIsDisplayed()
    }

    @Test
    fun `display name editor writes the profile name`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Edit display name").performClick()
        compose.onNodeWithContentDescription("Display name").performTextClearance()
        compose.onNodeWithContentDescription("Display name").performTextInput("Ada")
        compose.onNodeWithText("Save").performClick()

        assertEquals("Ada", vm.displayName.value)
        compose.onNodeWithText("Ada").assertIsDisplayed()
    }

    @Test
    fun `settings screen back invokes back`() {
        var backs = 0
        content(viewModel(), onBack = { backs++ })

        compose.onNodeWithContentDescription("Back").performClick()

        assertEquals(1, backs)
    }

    @Test
    fun `memory row opens the memory screen`() {
        var opened = 0
        compose.setContent {
            StrawberryTheme {
                SettingsScreen(viewModel(), onBack = {}, onMemory = { opened++ })
            }
        }

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("Clear chat history"))
        compose.onNodeWithContentDescription("Memory").performClick()

        assertEquals(1, opened)
    }
}
