package ai.strawberry

import ai.strawberry.assist.AssistRequest
import ai.strawberry.store.ChatStore
import ai.strawberry.ui.chat.ChatUiState
import ai.strawberry.ui.chat.ChatViewModel
import ai.strawberry.ui.chat.FeedItem
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.util.TypedValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Whole-app navigation over the real MainActivity graph. The graph builds a live agent loop per
 * send; this test never presses Send. Run-state cases drive the view model's state seam so the
 * run itself stays a fake (Robolectric cannot host the real network boundary).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class AppFlowTest {

    /** Runs before the activity rule so the home list sees seeded history on first composition. */
    @get:Rule(order = 0)
    val seed = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("display_name", "Six").commit()
            ChatStore(app).apply {
                clearAll()
                val first = newChat()
                saveMessage(first, "user", "Best mechanical keyboards")
                saveMessage(
                    first,
                    "assistant",
                    "Compared 12 models across four retailers. https://a.example https://b.example",
                )
                val second = newChat()
                saveMessage(second, "user", "Weekend in Copenhagen")
                saveMessage(second, "assistant", "Found flights, hotels, and local spots")
            }
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun `home renders seeded summaries from the store`() {
        compose.onNodeWithText("STRAWBERRY").assertIsDisplayed()
        compose.onNodeWithText("Best mechanical keyboards").assertIsDisplayed()
        compose.onNodeWithText("Weekend in Copenhagen").assertIsDisplayed()
        compose.onNodeWithContentDescription("Six, Account & settings").assertIsDisplayed()
    }

    @Test
    fun `new chat opens chat and back returns home`() {
        compose.onNodeWithText("+ New agent").performClick()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Message").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()
    }

    @Test
    fun `home card opens chat with its stored transcript`() {
        compose.onNodeWithContentDescription("Open chat: Best mechanical keyboards").performClick()

        compose.onNodeWithText("Chat").assertIsDisplayed()
        compose.onNodeWithText("Best mechanical keyboards").assertIsDisplayed()
        compose.onNodeWithText("Compared 12 models", substring = true).assertIsDisplayed()
    }

    @Test
    fun `settings opens from home and back returns home`() {
        compose.onNodeWithContentDescription("Six, Account & settings").performClick()

        compose.onNodeWithText("SETTINGS").assertIsDisplayed()
        compose.onNodeWithText("OPENCODE GO API KEY").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()
    }

    @Test
    fun `appearance choice persists from the settings screen`() {
        compose.onNodeWithContentDescription("Six, Account & settings").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("THEME"))

        compose.onNodeWithContentDescription("Theme Light").performClick()
        assertEquals(
            "Light",
            compose.activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("theme_mode", null),
        )
        compose.onNodeWithContentDescription("Theme System").performClick()
        assertEquals(
            "System",
            compose.activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("theme_mode", null),
        )
    }

    @Test
    fun `run state survives home and back and assist opens from the pending request`() {
        compose.onNodeWithContentDescription("Open chat: Weekend in Copenhagen").performClick()
        val vm = compose.activity.chatViewModel()
        val request = AssistRequest("https://cf.example")

        // The real graph's runner needs the network; inject the state a paused run would hold.
        vm.pushState(
            vm.state.value.copy(
                feed = listOf(FeedItem.Stuck(request.url)),
                assistRequest = request,
                isRunning = true,
            ),
        )
        // The pending request opens the assist screen by itself; back returns to the run.
        compose.onNodeWithText("Help needed").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()

        compose.onNodeWithContentDescription("Open chat: Weekend in Copenhagen").performClick()
        assertSame("the activity keeps one ChatViewModel", vm, compose.activity.chatViewModel())
        val state = vm.state.value
        assertTrue("the run is still going", state.isRunning)
        assertEquals("the feed is still there", listOf(FeedItem.Stuck(request.url)), state.feed)
        assertEquals("the pending assist request is still there", request, state.assistRequest)
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()

        compose.onNodeWithTag("run-status-pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Tap to help").performClick()
        compose.onNodeWithText("Help needed").assertIsDisplayed()
        compose.onNodeWithText("cf.example").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        assertTrue(vm.state.value.isRunning)
    }

    @Test
    fun `an interact url auto-opens the browser overlay over the chat`() {
        compose.onNodeWithContentDescription("Open chat: Weekend in Copenhagen").performClick()
        val vm = compose.activity.chatViewModel()

        vm.pushState(vm.state.value.copy(interactUrl = "https://shop.example/reviews"))

        compose.onNodeWithText("Browser").assertIsDisplayed()
        compose.onNodeWithText("shop.example").assertIsDisplayed()
        compose.onNodeWithTag("assist-chrome").assertIsDisplayed()

        // The overlay stacks over the chat, so the chat's own Back is still in the tree.
        compose.onAllNodesWithContentDescription("Back").onLast().performClick()
        compose.onNodeWithTag("assist-chrome").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertIsDisplayed()
    }

    @Test
    fun `pending assist replaces an agent browser overlay without double-hosting the webview`() {
        compose.onNodeWithContentDescription("Open chat: Weekend in Copenhagen").performClick()
        val vm = compose.activity.chatViewModel()

        vm.pushState(vm.state.value.copy(interactUrl = "https://shop.example/reviews"))
        compose.onNodeWithText("Browser").assertIsDisplayed()

        vm.pushState(vm.state.value.copy(assistRequest = AssistRequest("https://cf.example")))
        compose.onNodeWithText("Help needed").assertIsDisplayed()
        compose.onNodeWithText("cf.example").assertIsDisplayed()
        compose.onNodeWithTag("assist-chrome").assertIsDisplayed()
    }

    @Test
    fun `settings opens memory and back returns to settings`() {
        compose.onNodeWithContentDescription("Six, Account & settings").performClick()
        compose.onNodeWithText("SETTINGS").assertIsDisplayed()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("CLEAR CHAT HISTORY"))
        compose.onNodeWithContentDescription("Memory").performClick()
        compose.onNodeWithText("Shared memory").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("SETTINGS").assertIsDisplayed()
    }

    @Test
    fun `home opens Strawberry profile and group management flows through the app`() {
        compose.onAllNodesWithContentDescription("Open agent: Strawberry").onFirst().performClick()
        compose.onNodeWithText("Built-in supervisor").assertIsDisplayed()
        compose.onNodeWithText("Strawberry can't be deleted.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()

        compose.onNodeWithContentDescription("New group").performClick()
        compose.onNode(hasText("Strawberry") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Create group").performClick()
        compose.onNodeWithText("Group chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Manage group: Strawberry").performClick()
        compose.onNodeWithContentDescription("Group title").performTextClearance()
        compose.onNodeWithContentDescription("Group title").performTextInput("Team")
        compose.onNodeWithContentDescription("Save group title").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Team").assertIsDisplayed()
    }

    @Test
    fun `clearing history from settings keeps agents and returns home cleanly`() {
        val app = RuntimeEnvironment.getApplication() as StrawberryApp
        val helper = app.container.agentStore.create("University", "Portal.", "Check daily.")
        val helperMain = app.container.chatStore.mainThread(helper.id)
        app.container.chatStore.saveMessage(helperMain.id, "user", "Check the portal")
        app.container.chatStore.saveAgentMessage(helperMain.id, helper.id, "assistant", "All quiet.")

        compose.onNodeWithContentDescription("Six, Account & settings").performClick()
        compose.onNodeWithTag("settings-list").performScrollToNode(hasText("CLEAR CHAT HISTORY"))
        compose.onNodeWithText("CLEAR CHAT HISTORY").performClick()
        compose.onNodeWithText("CLEAR").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()

        assertTrue(app.container.agentStore.get(helper.id) != null)
        assertTrue(app.container.chatStore.summaries().isEmpty())
        val freshMain = app.container.chatStore.mainThread(helper.id)
        assertTrue(app.container.chatStore.messages(freshMain.id).isEmpty())
        compose.onNodeWithContentDescription("Open chat: Strawberry").performClick()
        compose.onNodeWithText("Ask Strawberry…").assertIsDisplayed()
    }

    @Test
    fun `background delivery refreshes the open chat and home card`() {
        val app = RuntimeEnvironment.getApplication() as StrawberryApp
        val chatId = app.container.chatStore.summaries()
            .first { it.title == "Weekend in Copenhagen" }.id
        compose.onNodeWithContentDescription("Open chat: Weekend in Copenhagen").performClick()
        app.container.chatStore.saveAgentMessage(
            chatId,
            app.container.agentStore.strawberry().id,
            "assistant",
            "Scheduled update: exam moved",
        )
        app.container.chatEvents.notifyChanged(chatId)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Scheduled update: exam moved")
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Scheduled update: exam moved").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Scheduled update: exam moved").assertIsDisplayed()
    }

    @Test
    fun `system back from chat returns home`() {
        compose.onNodeWithText("+ New agent").performClick()
        compose.onNodeWithText("Chat").assertIsDisplayed()

        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

        compose.onNodeWithText("RECENT CHATS").assertIsDisplayed()
    }

    @Test
    fun `manifest locks portrait, disables backup, and uses the dark app theme`() {
        val activity = compose.activity
        val info = activity.packageManager.getActivityInfo(activity.componentName, 0)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, info.screenOrientation)
        assertEquals(0, activity.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)

        val background = TypedValue()
        assertTrue(activity.theme.resolveAttribute(android.R.attr.windowBackground, background, true))
        assertEquals(0xFF0E0E0E.toInt(), background.data)
    }

    private fun MainActivity.chatViewModel(): ChatViewModel {
        val field = MainActivity::class.java.getDeclaredField("chatViewModel").apply { isAccessible = true }
        return field.get(this) as ChatViewModel
    }

    @Suppress("UNCHECKED_CAST")
    private fun ChatViewModel.pushState(state: ChatUiState) {
        val field = ChatViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
        (field.get(this) as MutableStateFlow<ChatUiState>).value = state
    }

    private companion object {
        const val PREFS = "strawberry"
    }
}
