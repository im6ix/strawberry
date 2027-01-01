package ai.strawberry.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserActionJsTest {

    @Test
    fun `click resolves ref, scrolls into view, and clicks`() {
        val outcome = withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var clicked = false;
                    var scrolled = false;
                    var btn = {
                      nodeType: 1, tagName: "BUTTON", isConnected: true, style: {},
                      scrollIntoView: function () { scrolled = true; },
                      focus: function () {},
                      click: function () { clicked = true; }
                    };
                    window.__strawberryRefs = { e1: btn };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            val raw = cx.evaluateString(
                scope,
                BrowserActionJs.script(BrowserActionJs.ACTION_CLICK, ref = "e1"),
                "act",
                1,
                null,
            ) as String
            assertEquals(true, ScriptableObject.getProperty(scope, "clicked"))
            assertEquals(true, ScriptableObject.getProperty(scope, "scrolled"))
            BrowserActionJs.parseOutcome(raw)
        }
        assertEquals(ActionOutcome.Ok, outcome)
    }

    @Test
    fun `type sets value and dispatches input and change events`() {
        val outcome = withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var events = [];
                    var input = {
                      nodeType: 1, tagName: "INPUT", isConnected: true, style: {}, value: "",
                      focus: function () {},
                      dispatchEvent: function (ev) { events.push(ev.type); }
                    };
                    window.__strawberryRefs = { e2: input };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            val raw = cx.evaluateString(
                scope,
                BrowserActionJs.script(BrowserActionJs.ACTION_TYPE, ref = "e2", text = "hello world"),
                "act",
                1,
                null,
            ) as String
            assertEquals("hello world", cx.evaluateString(scope, "input.value", "v", 1, null))
            assertEquals("input,change", cx.evaluateString(scope, "events.join(',')", "e", 1, null))
            BrowserActionJs.parseOutcome(raw)
        }
        assertEquals(ActionOutcome.Ok, outcome)
    }

    @Test
    fun `select picks option by label or value and rejects unknown option`() {
        withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var events = [];
                    var sel = {
                      nodeType: 1, tagName: "SELECT", isConnected: true, style: {},
                      selectedIndex: 0, value: "fall",
                      options: [
                        { text: "Fall", value: "fall" },
                        { text: "Spring", value: "spring" }
                      ],
                      dispatchEvent: function (ev) { events.push(ev.type); }
                    };
                    window.__strawberryRefs = { e3: sel };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            val okRaw = cx.evaluateString(
                scope,
                BrowserActionJs.script(BrowserActionJs.ACTION_SELECT, ref = "e3", option = "spring"),
                "act",
                1,
                null,
            ) as String
            assertEquals(ActionOutcome.Ok, BrowserActionJs.parseOutcome(okRaw))
            assertEquals(1.0, (cx.evaluateString(scope, "sel.selectedIndex", "i", 1, null) as Number).toDouble(), 0.0)
            assertEquals("input,change", cx.evaluateString(scope, "events.join(',')", "e", 1, null))

            val badRaw = cx.evaluateString(
                scope,
                BrowserActionJs.script(BrowserActionJs.ACTION_SELECT, ref = "e3", option = "Winter"),
                "bad",
                1,
                null,
            ) as String
            val bad = BrowserActionJs.parseOutcome(badRaw)
            assertTrue(bad is ActionOutcome.Error && bad.reason.contains("option not found"))
        }
    }

    @Test
    fun `check and uncheck toggle checkbox only when needed`() {
        withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var clicks = 0;
                    var cb = {
                      nodeType: 1, tagName: "INPUT", isConnected: true, style: {}, checked: false,
                      click: function () { clicks++; this.checked = !this.checked; }
                    };
                    window.__strawberryRefs = { e4: cb };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            val r1 = BrowserActionJs.parseOutcome(
                cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_CHECK, ref = "e4"), "a1", 1, null) as String,
            )
            val r2 = BrowserActionJs.parseOutcome(
                cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_CHECK, ref = "e4"), "a2", 1, null) as String,
            )
            val r3 = BrowserActionJs.parseOutcome(
                cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_UNCHECK, ref = "e4"), "a3", 1, null) as String,
            )
            assertEquals(ActionOutcome.Ok, r1)
            assertEquals(ActionOutcome.Ok, r2)
            assertEquals(ActionOutcome.Ok, r3)
            assertEquals(false, cx.evaluateString(scope, "cb.checked", "c", 1, null))
            assertEquals(2.0, (cx.evaluateString(scope, "clicks", "n", 1, null) as Number).toDouble(), 0.0)
        }
    }

    @Test
    fun `press dispatches key events and submits form on Enter`() {
        withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var keys = [];
                    var submitted = false;
                    var input = {
                      nodeType: 1, tagName: "INPUT", isConnected: true, style: {},
                      focus: function () {},
                      dispatchEvent: function (ev) { keys.push(ev.type + ":" + ev.key); },
                      form: { requestSubmit: function () { submitted = true; } }
                    };
                    window.__strawberryRefs = { e5: input };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            val res = BrowserActionJs.parseOutcome(
                cx.evaluateString(
                    scope,
                    BrowserActionJs.script(BrowserActionJs.ACTION_PRESS, ref = "e5", option = "Enter"),
                    "p",
                    1,
                    null,
                ) as String,
            )
            assertEquals(ActionOutcome.Ok, res)
            assertEquals(true, ScriptableObject.getProperty(scope, "submitted"))
            assertEquals(
                "keydown:Enter,keypress:Enter,keyup:Enter",
                cx.evaluateString(scope, "keys.join(',')", "k", 1, null),
            )
        }
    }

    @Test
    fun `scroll actions invoke window scroll helpers and stale refs fail cleanly`() {
        withStub { cx, scope ->
            cx.evaluateString(
                scope,
                """
                    var scrollLog = [];
                    window.innerHeight = 1000;
                    window.scrollBy = function (x, y) { scrollLog.push("by:" + y); };
                    window.scrollTo = function (x, y) { scrollLog.push("to:" + y); };
                    document.body = { scrollHeight: 4200 };
                """.trimIndent(),
                "setup",
                1,
                null,
            )
            assertEquals(
                ActionOutcome.Ok,
                BrowserActionJs.parseOutcome(
                    cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_SCROLL_DOWN), "s1", 1, null) as String,
                ),
            )
            assertEquals(
                ActionOutcome.Ok,
                BrowserActionJs.parseOutcome(
                    cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_SCROLL_UP), "s2", 1, null) as String,
                ),
            )
            assertEquals(
                ActionOutcome.Ok,
                BrowserActionJs.parseOutcome(
                    cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_SCROLL_TO_BOTTOM), "s3", 1, null) as String,
                ),
            )
            assertEquals("by:850,by:-850,to:4200", cx.evaluateString(scope, "scrollLog.join(',')", "l", 1, null))

            val stale = BrowserActionJs.parseOutcome(
                cx.evaluateString(scope, BrowserActionJs.script(BrowserActionJs.ACTION_CLICK, ref = "e99"), "st", 1, null) as String,
            )
            assertTrue(stale is ActionOutcome.Error && stale.reason.contains("stale ref"))
        }
    }

    @Suppress("DEPRECATION")
    private fun <T> withStub(block: (Context, Scriptable) -> T): T {
        val cx = Context.enter()
        try {
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            cx.evaluateString(scope, "var window = {}; var document = { body: {} };", "init", 1, null)
            return block(cx, scope)
        } finally {
            Context.exit()
        }
    }
}
