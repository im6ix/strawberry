package ai.strawberry.store

import ai.strawberry.net.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatStoreTest {

    @Test
    fun `messages round-trip in order`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val chat = store.newChat()

        store.saveMessage(chat, "user", "find rust headless browsers")
        store.saveMessage(chat, "assistant", "Here are three candidates.")

        assertEquals(
            listOf(
                ChatMessage("user", "find rust headless browsers"),
                ChatMessage("assistant", "Here are three candidates."),
            ),
            store.messages(chat),
        )
    }

    @Test
    fun `new chats are isolated`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())
        val first = store.newChat()
        val second = store.newChat()

        store.saveMessage(first, "user", "one")
        store.saveMessage(second, "user", "two")

        assertEquals(listOf(ChatMessage("user", "one")), store.messages(first))
        assertEquals(listOf(ChatMessage("user", "two")), store.messages(second))
    }

    @Test
    fun `new chat ids are distinct`() {
        val store = ChatStore(RuntimeEnvironment.getApplication())

        assertNotEquals(store.newChat(), store.newChat())
    }
}
