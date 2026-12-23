package ai.strawberry.ui.assist

import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.ui.theme.StrawberryTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import android.view.View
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
        manual: Boolean = false,
        onCheckAgain: (String) -> Unit = {},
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
                    manual = manual,
                    onCheckAgain = onCheckAgain,
                )
            }
        }
    }

    @Test
    fun `displaying the shared webview restores visibility after an offscreen fetch hid it`() {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        val view = engine.webView()
        view.visibility = View.INVISIBLE
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = {},
                    onBack = {},
                    url = "https://shop.example/reviews",
                    manual = true,
                )
            }
        }
        compose.waitForIdle()

        assertEquals(View.VISIBLE, view.visibility)
    }

    @Test
    fun `browser chrome navigates and reloads the shared webview`() {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = {},
                    onBack = {},
                    url = "https://shop.example/reviews",
                )
            }
        }
        val shadow = org.robolectric.Shadows.shadowOf(engine.webView())
        shadow.pushEntryToHistory("https://first.example")
        shadow.pushEntryToHistory("https://second.example")

        compose.onNodeWithContentDescription("Browser back").performClick()
        compose.onNodeWithContentDescription("Browser forward").performClick()
        compose.onNodeWithContentDescription("Reload page").performClick()

        assertEquals(1, shadow.goBackInvocations)
        assertEquals(1, shadow.goForwardInvocations)
        assertEquals(1, shadow.reloadInvocations)
    }

    @Test
    fun `manual mode shows browser chrome without assist copy`() {
        content(manual = true)

        compose.onNodeWithText("Help needed").assertDoesNotExist()
        compose.onNodeWithText("Agent paused").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertDoesNotExist()
        compose.onNodeWithText("Cancel run").assertDoesNotExist()
        compose.onNodeWithText("Browser").assertIsDisplayed()
        compose.onNodeWithText("kevchorn.com").assertIsDisplayed()
        compose.onNodeWithTag("assist-chrome").assertIsDisplayed()
        compose.onNodeWithTag("assist-webview").assertExists()
    }

    @Test
    fun `manual mode back returns without touching the run`() {
        var back = 0
        var stopped = 0
        content(manual = true, onStop = { stopped++ }, onBack = { back++ })

        compose.onNodeWithContentDescription("Back").performClick()

        assertEquals(1, back)
        assertEquals(0, stopped)
    }

    @Test
    fun `manual check again hands the current page url back`() {
        var checked: String? = null
        content(
            url = "https://kevchorn.com/verify",
            manual = true,
            onCheckAgain = { checked = it },
        )

        compose.onNodeWithText("Check page again").performClick()

        assertEquals("https://kevchorn.com/verify", checked)
    }

    @Test
    fun `agent-opened tab does not reload the page the engine already loaded`() {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = {},
                    onBack = {},
                    url = "https://shop.example/reviews",
                    manual = true,
                    loadOnOpen = false,
                )
            }
        }

        val shadow = org.robolectric.Shadows.shadowOf(engine.webView())
        assertEquals(null, shadow.lastLoadedUrl)
    }

    @Test
    fun `manual mode address bar loads a typed url`() {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = {},
                    onBack = {},
                    url = "https://start.example",
                    manual = true,
                )
            }
        }

        compose.onNodeWithContentDescription("Address").performTextInput("https://typed.example/page")
        compose.onNodeWithContentDescription("Go").performClick()

        val shadow = org.robolectric.Shadows.shadowOf(engine.webView())
        assertEquals("https://typed.example/page", shadow.lastLoadedUrl)
    }

    @Test
    fun `manual mode address bar prefixes https when missing`() {
        val engine = AndroidWebViewEngine(RuntimeEnvironment.getApplication())
        compose.setContent {
            StrawberryTheme {
                AssistScreen(
                    engine = engine,
                    onStop = {},
                    onBack = {},
                    url = "",
                    manual = true,
                )
            }
        }

        compose.onNodeWithContentDescription("Address").performTextInput("shop.example/reviews")
        compose.onNodeWithContentDescription("Go").performClick()

        val shadow = org.robolectric.Shadows.shadowOf(engine.webView())
        assertEquals("https://shop.example/reviews", shadow.lastLoadedUrl)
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
    fun `assist screen back invokes back`() {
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
