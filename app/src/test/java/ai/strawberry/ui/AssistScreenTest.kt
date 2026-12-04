package ai.strawberry.ui

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h830dp")
class AssistScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun content(
        url: String = "https://kevchorn.com/verify",
        onStop: () -> Unit = {},
        onBack: () -> Unit = {},
        onContinue: () -> Unit = {},
    ) {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = onStop,
                    onBack = onBack,
                    url = url,
                    onContinue = onContinue,
                )
            }
        }
    }

    @Test
    fun `help title status and pending address render`() {
        content()

        compose.onNodeWithText("Help needed").assertIsDisplayed()
        compose.onNodeWithText("One quick check").assertIsDisplayed()
        compose.onNodeWithText("The site needs to verify you're human.").assertIsDisplayed()
        compose.onNodeWithText("Strawberry will wait until you finish.").assertIsDisplayed()
        compose.onNodeWithText("Agent paused").assertIsDisplayed()
        compose.onNodeWithText("waiting for you").assertIsDisplayed()
        compose.onNodeWithText("kevchorn.com").assertIsDisplayed()
        compose.onNodeWithTag("assist-chrome").assertIsDisplayed()
        compose.onNodeWithTag("assist-webview").assertExists()
    }

    @Test
    fun `cancel run invokes stop`() {
        var stops = 0
        content(onStop = { stops++ })

        compose.onNodeWithText("Cancel run").performClick()

        assertEquals(1, stops)
    }

    @Test
    fun `back invokes back`() {
        var backs = 0
        content(onBack = { backs++ })

        compose.onNodeWithContentDescription("Back").performClick()

        assertEquals(1, backs)
    }

    @Test
    fun `continue retries without stopping the run`() {
        var continues = 0
        var stops = 0
        content(onContinue = { continues++ }, onStop = { stops++ })

        compose.onNodeWithText("Continue").performClick()

        assertEquals(1, continues)
        assertEquals(0, stops)
        compose.onNodeWithTag("assist-webview").assertExists()
    }
}
