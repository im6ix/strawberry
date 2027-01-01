package ai.strawberry.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnapshotJsTest {

    @Test
    fun `emits headings, links, buttons, inputs, and refs in dom order`() {
        val stub = domHelpers + """
            var h1 = el("H1", { textContent: "Overview" });
            var link = el("A", { href: "https://portal.uni.edu/grades", textContent: "Grades" });
            var email = el("INPUT", { type: "email", placeholder: "Email", value: "sam@uni.edu" });
            var submit = el("BUTTON", { textContent: "Sign in" });
            var body = el("BODY", {}, [h1, link, email, submit]);
            var document = makeDoc("Student portal", "https://portal.uni.edu", body);
            var window = { location: { href: "https://portal.uni.edu" } };
        """.trimIndent()

        val snap = runSnapshot(stub, "https://portal.uni.edu")
        assertEquals("Student portal", snap.title)
        assertEquals("https://portal.uni.edu", snap.url)
        assertFalse(snap.truncated)
        assertEquals(
            listOf(
                """page "Student portal" https://portal.uni.edu""",
                """heading "Overview"""",
                """link "Grades" [ref=e1]""",
                """textbox "Email" value="sam@uni.edu" [ref=e2]""",
                """button "Sign in" [ref=e3]""",
            ).joinToString("\n"),
            snap.snapshot,
        )
    }

    @Test
    fun `never includes password values in snapshot`() {
        val stub = domHelpers + """
            var pw = el("INPUT", { type: "password", placeholder: "Password", value: "super-secret-123" });
            var body = el("BODY", {}, [pw]);
            var document = makeDoc("Login", "https://example.com/login", body);
            var window = { location: { href: "https://example.com/login" } };
        """.trimIndent()

        val snap = runSnapshot(stub, "https://example.com/login")
        assertFalse(snap.snapshot.contains("super-secret-123"))
        assertFalse(snap.snapshot.contains("value="))
        assertTrue(snap.snapshot.contains("""textbox "Password" [password] [ref=e1]"""))
    }

    @Test
    fun `omits hidden elements and gives no ref to disabled controls`() {
        val stub = domHelpers + """
            var hiddenStyle = el("BUTTON", { textContent: "Hidden", style: { display: "none" } });
            var hiddenAttr = el("BUTTON", { textContent: "AttrHidden", hidden: true });
            var ariaHidden = el("BUTTON", { textContent: "AriaHidden", attrs: { "aria-hidden": "true" } });
            var hiddenInput = el("INPUT", { type: "hidden", value: "csrf" });
            var disabledBtn = el("BUTTON", { textContent: "Disabled", disabled: true });
            var activeBtn = el("BUTTON", { textContent: "Active" });
            var body = el("BODY", {}, [hiddenStyle, hiddenAttr, ariaHidden, hiddenInput, disabledBtn, activeBtn]);
            var document = makeDoc("Page", "https://example.com", body);
            var window = { location: { href: "https://example.com" } };
        """.trimIndent()

        val snap = runSnapshot(stub, "https://example.com")
        assertFalse(snap.snapshot.contains("Hidden"))
        assertFalse(snap.snapshot.contains("csrf"))
        assertTrue(snap.snapshot.contains("""button "Disabled" [disabled]"""))
        assertFalse(snap.snapshot.contains("""button "Disabled" [disabled] [ref="""))
        assertTrue(snap.snapshot.contains("""button "Active" [ref=e1]"""))
    }

    @Test
    fun `handles checkbox, combobox, open shadow root, same-origin and cross-origin iframes, and canvas`() {
        val stub = domHelpers + """
            var cb = el("INPUT", { type: "checkbox", attrs: { "aria-label": "Remember me" }, checked: true });
            var sel = el("SELECT", {
                attrs: { "aria-label": "Term" },
                selectedIndex: 1,
                options: [{ text: "Fall" }, { text: "Spring" }]
            });
            var shadowHost = el("DIV", {}, []);
            shadowHost.shadowRoot = { childNodes: [el("BUTTON", { textContent: "Inside Shadow" })] };
            var sameFrame = el("IFRAME", {});
            sameFrame.contentDocument = { body: el("BODY", {}, [el("BUTTON", { textContent: "Inside Frame" })]) };
            var crossFrame = el("IFRAME", {});
            var canvas = el("CANVAS", {});
            var body = el("BODY", {}, [cb, sel, shadowHost, sameFrame, crossFrame, canvas]);
            var document = makeDoc("Mixed", "https://example.com", body);
            var window = { location: { href: "https://example.com" } };
        """.trimIndent()

        val snap = runSnapshot(stub, "https://example.com")
        assertTrue(snap.snapshot.contains("""checkbox "Remember me" [checked] [ref=e1]"""))
        assertTrue(snap.snapshot.contains("""combobox "Term" value="Spring" options="Fall | Spring" [ref=e2]"""))
        assertTrue(snap.snapshot.contains("""button "Inside Shadow" [ref=e3]"""))
        assertTrue(snap.snapshot.contains("""button "Inside Frame" [ref=e4]"""))
        assertTrue(snap.snapshot.contains("""unsupported "cross-origin iframe""""))
        assertTrue(snap.snapshot.contains("""unsupported "canvas""""))
    }

    @Test
    fun `truncates oversized pages to snapshot budget`() {
        val stub = domHelpers + """
            var kids = [];
            for (var i = 0; i < 400; i++) {
                kids.push(textNode("Paragraph number " + i + " with plenty of filler words to exceed the cap."));
            }
            var body = el("BODY", {}, kids);
            var document = makeDoc("Huge", "https://example.com", body);
            var window = { location: { href: "https://example.com" } };
        """.trimIndent()

        val snap = runSnapshot(stub, "https://example.com")
        assertTrue(snap.truncated)
        assertTrue(snap.snapshot.length <= SnapshotJs.MAX_SNAPSHOT_CHARS)
    }

    private fun runSnapshot(stubDom: String, url: String): BrowserSnapshot =
        withScope(stubDom) { cx, scope ->
            val raw = cx.evaluateString(scope, SnapshotJs.SNIPPET, "snapshot", 1, null) as String
            SnapshotJs.parse(raw, url)
        }

    @Suppress("DEPRECATION")
    private fun <T> withScope(stubDom: String, block: (Context, Scriptable) -> T): T {
        val cx = Context.enter()
        try {
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            cx.evaluateString(scope, stubDom, "stub-dom", 1, null)
            return block(cx, scope)
        } finally {
            Context.exit()
        }
    }

    private val domHelpers = """
        function textNode(value) {
          return { nodeType: 3, nodeValue: value };
        }
        function el(tag, props, children) {
          props = props || {};
          var attrs = props.attrs || {};
          var node = {
            nodeType: 1,
            tagName: tag,
            childNodes: children || [],
            style: props.style || {},
            hidden: !!props.hidden,
            disabled: !!props.disabled,
            checked: !!props.checked,
            type: props.type || "",
            href: props.href || "",
            placeholder: props.placeholder || "",
            value: props.value !== undefined ? props.value : "",
            textContent: props.textContent || "",
            innerText: props.innerText || props.textContent || "",
            options: props.options || [],
            selectedIndex: props.selectedIndex !== undefined ? props.selectedIndex : -1,
            getAttribute: function (k) { return attrs[k] !== undefined ? attrs[k] : null; }
          };
          for (var i = 0; i < node.childNodes.length; i++) {
            node.childNodes[i].parentNode = node;
          }
          return node;
        }
        function makeDoc(title, url, body) {
          return { title: title, URL: url, body: body };
        }
    """.trimIndent() + "\n"
}
