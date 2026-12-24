package ai.strawberry.ui.memory

import ai.strawberry.store.AgentStore
import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemorySource
import ai.strawberry.store.MemoryStore
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class MemoryScreenTest {

    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var agents: AgentStore
    private lateinit var memories: MemoryStore

    @Before
    fun setUp() {
        app.deleteDatabase("strawberry.db")
        agents = AgentStore(app)
        memories = MemoryStore(app)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `renders grouped memory sources and edits an entry inline`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.", avatarEmoji = "🗓️")
        val now = System.currentTimeMillis()
        memories.remember(MemoryScope.SHARED, null, "Lives in Berlin.", MemorySource.EXPLICIT, now = now)
        val rule = memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", MemorySource.SWEEP, now = now)!!
        val vm = MemoryViewModel(memories, agents, scope)
        compose.setContent {
            StrawberryTheme { MemoryScreen(vm, onBack = {}) }
        }

        compose.onNodeWithText("Shared memory").assertIsDisplayed()
        compose.onNodeWithText("Lives in Berlin.").assertIsDisplayed()
        compose.onNodeWithText("Saved explicitly", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Calendar").assertIsDisplayed()
        compose.onNodeWithText("Exams are red.").assertIsDisplayed()
        compose.onNodeWithText("Curated by Strawberry", substring = true).assertIsDisplayed()

        compose.onNodeWithContentDescription("Edit memory: Exams are red.").performClick()
        compose.onNodeWithContentDescription("Edit memory text").performTextClearance()
        compose.onNodeWithContentDescription("Edit memory text").performTextInput("Exams red, quizzes green.")
        compose.onNodeWithContentDescription("Save memory").performClick()

        assertEquals("Exams red, quizzes green.", memories.entry(rule.id)!!.text)
        compose.onNodeWithText("Exams red, quizzes green.").assertIsDisplayed()
    }

    @Test
    fun `delete requires confirmation and removes the entry`() {
        val calendar = agents.create("Calendar", "Events.", "Track events.")
        val entry = memories.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", now = 100)!!
        val vm = MemoryViewModel(memories, agents, scope)
        compose.setContent {
            StrawberryTheme { MemoryScreen(vm, onBack = {}) }
        }

        compose.onNodeWithContentDescription("Delete memory: Exams are red.").performClick()
        compose.onNodeWithText("Delete memory?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Exams are red.").assertIsDisplayed()

        compose.onNodeWithContentDescription("Delete memory: Exams are red.").performClick()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
        assertNull(memories.entry(entry.id))
        compose.onAllNodesWithText("No private memory yet.").assertCountEquals(2)
    }
}
