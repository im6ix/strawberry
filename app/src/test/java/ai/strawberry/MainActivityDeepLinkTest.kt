package ai.strawberry

import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.ApprovalKind
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityDeepLinkTest {

    private lateinit var app: StrawberryApp

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as StrawberryApp
        app.container.chatStore.clearAll()
        app.container.scheduleStore.clearAll()
    }

    private fun seedChat(): Long {
        val store = app.container.chatStore
        val chat = store.newChat()
        store.saveMessage(chat, "user", "Uni updates")
        store.saveMessage(chat, "assistant", "Quiz moved to Friday.")
        return chat
    }

    @Test
    fun `fresh launch without history opens Strawberry default chat`() {
        val strawberry = app.container.agentStore.strawberry()
        val main = app.container.chatStore.mainThread(strawberry.id)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val state = activity.chatViewModel().state.value
            assertEquals(main.id, state.chatId)
            assertEquals("Strawberry", state.agentName)
            assertEquals("Strawberry", state.threadTitle)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `cold start intent opens the bound chat`() {
        val chatId = seedChat()
        val intent = Intent(app, MainActivity::class.java)
            .putExtra(ScheduleNotifier.EXTRA_CHAT_ID, chatId)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            assertEquals(chatId, activity.chatViewModel().state.value.chatId)
        } finally {
            controller.pause().stop().destroy()
        }
    }


    @Test
    fun `approval notification intent focuses that card in the open chat`() {
        val chatId = seedChat()
        val strawberry = app.container.agentStore.strawberry()
        val approval = app.container.approvalStore.createPending(
            threadId = chatId,
            requestingAgentId = strawberry.id,
            kind = ApprovalKind.ASK_USER,
            capability = null,
            toolName = "ask_user",
            toolCallId = "call_1",
            question = "Proceed?",
            options = listOf("Yes"),
            expiresAt = System.currentTimeMillis() + 60_000L,
            now = System.currentTimeMillis(),
            checkpointPayload = { "{}" },
        )
        val intent = Intent(app, MainActivity::class.java)
            .putExtra(ScheduleNotifier.EXTRA_CHAT_ID, chatId)
            .putExtra(ScheduleNotifier.EXTRA_APPROVAL_ID, approval.id)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        try {
            val state = controller.get().chatViewModel().state.value
            assertEquals(chatId, state.chatId)
            assertEquals(approval.id, state.focusedApprovalId)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `stale notification for a deleted chat does not open an orphan chat`() {
        val deletedChat = seedChat()
        app.container.chatStore.clearAll()
        val intent = Intent(app, MainActivity::class.java)
            .putExtra(ScheduleNotifier.EXTRA_CHAT_ID, deletedChat)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            assertEquals(null, activity.chatViewModel().state.value.chatId)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `new intent opens the bound chat in an existing activity`() {
        val chatId = seedChat()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val intent = Intent(app, MainActivity::class.java)
                .putExtra(ScheduleNotifier.EXTRA_CHAT_ID, chatId)
            controller.newIntent(intent)
            assertEquals(chatId, activity.chatViewModel().state.value.chatId)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun MainActivity.chatViewModel(): ai.strawberry.ui.chat.ChatViewModel {
        val field = MainActivity::class.java.getDeclaredField("chatViewModel").apply { isAccessible = true }
        return field.get(this) as ai.strawberry.ui.chat.ChatViewModel
    }
}
