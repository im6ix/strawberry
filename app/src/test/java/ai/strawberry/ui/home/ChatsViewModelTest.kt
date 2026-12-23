package ai.strawberry.ui.home

import ai.strawberry.store.ChatStore
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatsViewModelTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val prefs get() = app.getSharedPreferences("strawberry", Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun viewModel(store: ChatStore = ChatStore(app)) = ChatsViewModel(store, scope, prefs)

    @Test
    fun `refresh reloads summaries after a new chat`() {
        val store = ChatStore(app)
        val first = store.newChat()
        store.saveMessage(first, "user", "Best mechanical keyboards")
        val vm = viewModel(store)

        assertEquals(listOf("Best mechanical keyboards"), vm.summaries.value.map { it.title })

        val second = store.newChat()
        store.saveMessage(second, "user", "Weekend in Copenhagen")
        store.saveMessage(second, "assistant", "Found flights and hotels")
        vm.refresh()

        assertEquals(
            listOf("Weekend in Copenhagen", "Best mechanical keyboards"),
            vm.summaries.value.map { it.title },
        )
    }

    @Test
    fun `message-less chats are filtered out`() {
        val store = ChatStore(app)
        store.newChat()
        val withMessage = store.newChat()
        store.saveMessage(withMessage, "user", "Standing desk research")
        val vm = viewModel(store)

        vm.refresh()

        assertEquals(listOf("Standing desk research"), vm.summaries.value.map { it.title })
    }

    @Test
    fun `display name is read from prefs and refreshed`() {
        prefs.edit().putString("display_name", "Six").commit()
        val vm = viewModel()

        assertEquals("Six", vm.displayName.value)

        prefs.edit().putString("display_name", "Ada").commit()
        vm.refresh()

        assertEquals("Ada", vm.displayName.value)
    }

    @Test
    fun `display name defaults to blank when prefs has none`() {
        assertTrue(viewModel().displayName.value.isBlank())
    }
}
