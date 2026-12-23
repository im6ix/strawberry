package ai.strawberry.ui.home

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.theme.StrawberryTheme
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class HomeScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Two answered chats, seeded newest last so id order gives a deterministic stack. */
    private fun seededStore(): ChatStore = ChatStore(app).apply {
        val first = newChat()
        saveMessage(first, "user", "Best mechanical keyboards")
        saveMessage(first, "assistant", "Compared 12 models across four retailers. https://a.example https://b.example")
        val second = newChat()
        saveMessage(second, "user", "Weekend in Copenhagen")
        saveMessage(second, "assistant", "Found flights, hotels, and local spots")
    }

    private fun viewModel(store: ChatStore): ChatsViewModel {
        app.getSharedPreferences("strawberry", Context.MODE_PRIVATE)
            .edit().putString("display_name", "Six").commit()
        return ChatsViewModel(store, scope, app.getSharedPreferences("strawberry", Context.MODE_PRIVATE))
    }

    @Test
    fun `home shows wordmark recent chats and account bar`() {
        val vm = viewModel(seededStore())
        compose.setContent {
            StrawberryTheme {
                HomeScreen(vm, onNewChat = {}, onOpenChat = {}, onSettings = {})
            }
        }

        compose.onNodeWithText("strawberry").assertIsDisplayed()
        compose.onNodeWithText("+ New agent").assertIsDisplayed()
        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()
        compose.onNodeWithText("Best mechanical keyboards").assertIsDisplayed()
        compose.onNodeWithText("Weekend in Copenhagen").assertIsDisplayed()
        compose.onNodeWithText("Compared 12 models", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2 sources", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Six").assertIsDisplayed()
        compose.onNodeWithText("Account & settings").assertIsDisplayed()
    }

    @Test
    fun `tapping a card opens that chat`() {
        val store = seededStore()
        val vm = viewModel(store)
        var opened: Long? = null
        compose.setContent {
            StrawberryTheme {
                HomeScreen(vm, onNewChat = {}, onOpenChat = { opened = it }, onSettings = {})
            }
        }

        compose.onNodeWithContentDescription("Open chat: Best mechanical keyboards").performClick()

        assertEquals(store.summaries().last().id, opened)
    }

    @Test
    fun `home always lists Strawberry default chat and opens its main thread`() {
        val agents = AgentStore(app)
        val store = ChatStore(app)
        val vm = ChatsViewModel(
            store,
            scope,
            app.getSharedPreferences("strawberry", Context.MODE_PRIVATE),
            agents,
        )
        var opened: Long? = null
        compose.setContent {
            StrawberryTheme {
                HomeScreen(vm, onNewChat = {}, onOpenChat = { opened = it }, onSettings = {})
            }
        }

        compose.onNodeWithContentDescription("Open chat: Strawberry").assertIsDisplayed().performClick()

        assertEquals(store.mainThread(agents.strawberry().id).id, opened)
    }

    @Test
    fun `new chat and account bar invoke their callbacks`() {
        val vm = viewModel(seededStore())
        var newChats = 0
        var settings = 0
        compose.setContent {
            StrawberryTheme {
                HomeScreen(
                    vm,
                    onNewChat = { newChats++ },
                    onOpenChat = {},
                    onSettings = { settings++ },
                )
            }
        }

        compose.onNodeWithText("+ New agent").performClick()
        compose.onNodeWithContentDescription("Six, Account & settings").performClick()

        assertEquals(1, newChats)
        assertEquals(1, settings)
    }
}
