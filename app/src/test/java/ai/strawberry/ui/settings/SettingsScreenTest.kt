package ai.strawberry.ui.settings

import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.ModelInfo
import ai.strawberry.settings.KeyProvider
import ai.strawberry.settings.SecurePrefs
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import ai.strawberry.ui.theme.ThemeMode
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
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

        compose.onNodeWithText("SETTINGS").assertIsDisplayed()
        compose.onNodeWithText("SIX").assertIsDisplayed()
        compose.onNodeWithText("LOCAL PROFILE · ON THIS DEVICE").assertIsDisplayed()
        compose.onNodeWithText("AGENT").assertIsDisplayed()
        compose.onNodeWithText("APPEARANCE").assertIsDisplayed()

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("STORAGE & PRIVACY"))
        compose.onNodeWithText("STORAGE & PRIVACY").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("ABOUT"))
        compose.onNodeWithText("ABOUT").assertIsDisplayed()
        compose.onNodeWithText("0.1.9").assertIsDisplayed()

        compose.onNodeWithText("OPEN SOURCE LICENSES").performClick()
        compose.onNodeWithText("SIL OPEN FONT LICENSE", substring = true).assertIsDisplayed()
    }

    @Test
    fun `appearance selector persists light dark and system`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("THEME"))
        compose.onNodeWithContentDescription("Theme Light").performClick()
        assertEquals(ThemeMode.Light, vm.themeMode.value)
        assertEquals("Light", prefs.getString("theme_mode", null))

        compose.onNodeWithContentDescription("Theme System").performClick()
        assertEquals(ThemeMode.System, vm.themeMode.value)
        assertEquals("System", prefs.getString("theme_mode", null))

        compose.onNodeWithContentDescription("Theme Dark").performClick()
        assertEquals(ThemeMode.Dark, vm.themeMode.value)
        assertEquals("Dark", prefs.getString("theme_mode", null))
    }

    @Test
    fun `search filters settings and highlights matches`() {
        prefs.edit().putString("display_name", "Six").commit()
        content(viewModel())

        compose.onNodeWithContentDescription("Search settings").performClick()
        compose.onNodeWithContentDescription("Search settings").performTextInput("model")

        compose.onNodeWithText("DEFAULT MODEL").assertIsDisplayed()
        compose.onNodeWithText("AGENT").assertIsDisplayed()
        compose.onNodeWithText("OPENCODE GO API KEY").assertDoesNotExist()
        compose.onNodeWithText("MEMORY").assertDoesNotExist()
        compose.onNodeWithText("LOCAL PROFILE · ON THIS DEVICE").assertDoesNotExist()

        compose.onNodeWithContentDescription("Search settings").performTextClearance()
        compose.onNodeWithContentDescription("Search settings").performTextInput("zzz")
        compose.onNodeWithText("NO SETTINGS MATCH").assertIsDisplayed()
    }

    @Test
    fun `highlightMatches marks each case insensitive match`() {
        val result = highlightMatches("Model default model", "model", Color(0xFFFFE58A))

        assertEquals("Model default model", result.text)
        assertEquals(listOf(0 to 5, 14 to 19), result.spanStyles.map { it.start to it.end })
    }

    @Test
    fun `approval expiry sheet saves a choice`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("APPROVAL EXPIRY"))
        compose.onNodeWithText("APPROVAL EXPIRY").performClick()
        compose.onNodeWithText("48 HOURS").performClick()

        assertEquals(48L, vm.approvalTtlHours.value)
        assertEquals(48L, prefs.getLong("approval_ttl_hours", 0L))
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("48 HOURS"))
        compose.onNodeWithText("48 HOURS").assertIsDisplayed()
    }

    @Test
    fun `stored api key renders masked and the editor toggles visibility`() {
        secure.saveApiKey("sk-live-secret")
        content(viewModel())

        compose.onNodeWithText("OPENCODE GO API KEY").assertIsDisplayed()
        compose.onNodeWithText("••••••••••••••••").assertIsDisplayed()
        compose.onNodeWithText("sk-live-secret").assertDoesNotExist()

        compose.onNodeWithContentDescription("OpenCode Go API key").performClick()
        compose.onNodeWithContentDescription("API key").performTextInput("sk-new-key")
        compose.onNodeWithContentDescription("Show API key").performClick()
        compose.onNodeWithContentDescription("Hide API key").assertIsDisplayed()
        compose.onNodeWithText("SAVE").performClick()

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

        compose.onNodeWithText("2 CONVERSATIONS · STORED LOCALLY").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("CLEAR CHAT HISTORY"))
        compose.onNodeWithText("CLEAR CHAT HISTORY").performClick()
        compose.onNodeWithText("CLEAR CHAT HISTORY?").assertIsDisplayed()
        compose.onNodeWithText("SCHEDULED CHECK", substring = true).assertIsDisplayed()
        assertEquals("nothing cleared before confirmation", 2, store.summaries().size)

        compose.onNodeWithText("CANCEL").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("CLEAR CHAT HISTORY"))
        compose.onNodeWithText("CLEAR CHAT HISTORY").performClick()
        compose.onNodeWithText("CLEAR").performClick()

        assertTrue(store.summaries().isEmpty())
        compose.onNodeWithText("0 CONVERSATIONS · STORED LOCALLY").assertIsDisplayed()
    }

    @Test
    fun `default model picker lists catalog names and saves a choice`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Default model: DeepSeek V4.1 Flash").performClick()
        compose.onNodeWithText("KIMI K3").assertIsDisplayed()
        compose.onNodeWithText("KIMI K3").performClick()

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

        compose.onNodeWithText("BRAND NEW MODEL").assertIsDisplayed()
    }

    @Test
    fun `display name editor writes the profile name`() {
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Edit display name").performClick()
        compose.onNodeWithContentDescription("Display name").performTextClearance()
        compose.onNodeWithContentDescription("Display name").performTextInput("Ada")
        compose.onNodeWithText("SAVE").performClick()

        assertEquals("Ada", vm.displayName.value)
        compose.onNodeWithText("ADA").assertIsDisplayed()
    }

    @Test
    fun `display name editor rejects a blank name`() {
        prefs.edit().putString("display_name", "Six").commit()
        val vm = viewModel()
        content(vm)

        compose.onNodeWithContentDescription("Edit display name").performClick()
        compose.onNodeWithContentDescription("Display name").performTextClearance()
        compose.onNodeWithText("SAVE").performClick()

        assertEquals("Six", vm.displayName.value)
        assertEquals("Six", prefs.getString("display_name", null))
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

        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("CLEAR CHAT HISTORY"))
        compose.onNodeWithContentDescription("Memory").performClick()

        assertEquals(1, opened)
    }
}
