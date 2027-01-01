package ai.strawberry.browse

import org.json.JSONObject

/** Compact Playwright-style semantic view of the current WebView page. */
data class BrowserSnapshot(
    val url: String,
    val title: String,
    val snapshot: String,
    val truncated: Boolean = false,
)

/**
 * ES5 JavaScript injected into the shared WebView to build a semantic snapshot and populate
 * `window.__strawberryRefs` with short refs (`e1`, `e2`, ...) for visible, enabled controls.
 * Kept strictly ES5 so Rhino can run the exact same script in JVM unit tests.
 */
object SnapshotJs {

    const val REFS_KEY = "__strawberryRefs"
    const val MAX_SNAPSHOT_CHARS = PageTextExtractor.MAX_TEXT_CHARS
    const val MAX_REFS = 200

    val SNIPPET: String = """
        (function () {
          var MAX_CHARS = $MAX_SNAPSHOT_CHARS;
          var MAX_REFS = $MAX_REFS;
          var refs = {};
          window.$REFS_KEY = refs;
          var refCounter = 0;
          var lines = [];
          var totalChars = 0;
          var truncated = false;

          function clean(s) {
            return String(s == null ? "" : s).replace(/\s+/g, " ").trim();
          }
          function cap(s, max) {
            var t = clean(s);
            return t.length > max ? t.slice(0, max).trim() : t;
          }
          function quote(s) {
            return '"' + String(s).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"';
          }
          function pushLine(line) {
            if (truncated || !line) return;
            var next = totalChars + line.length + (lines.length ? 1 : 0);
            if (next > MAX_CHARS) {
              truncated = true;
              return;
            }
            lines.push(line);
            totalChars = next;
          }

          var SKIP_TAGS = {
            SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, TEMPLATE: 1,
            META: 1, LINK: 1, HEAD: 1, TITLE: 1
          };
          var INTERACTIVE_ROLES = {
            button: 1, link: 1, textbox: 1, searchbox: 1, combobox: 1,
            checkbox: 1, radio: 1, tab: 1, menuitem: 1, "switch": 1
          };
          var KNOWN_ROLES = {
            button: 1, link: 1, textbox: 1, searchbox: 1, combobox: 1,
            checkbox: 1, radio: 1, tab: 1, menuitem: 1, "switch": 1,
            heading: 1
          };

          function getAttr(el, name) {
            return el && el.getAttribute ? el.getAttribute(name) : null;
          }

          function isVisible(el) {
            if (!el || el.nodeType !== 1) return false;
            if (el.hidden === true) return false;
            if (getAttr(el, "aria-hidden") === "true") return false;
            var tag = (el.tagName || "").toUpperCase();
            if (tag === "INPUT" && String(el.type || "").toLowerCase() === "hidden") return false;
            if (el.style) {
              if (el.style.display === "none" || el.style.visibility === "hidden" || el.style.visibility === "collapse") {
                return false;
              }
            }
            if (typeof window.getComputedStyle === "function") {
              try {
                var cs = window.getComputedStyle(el);
                if (cs && (cs.display === "none" || cs.visibility === "hidden" || cs.visibility === "collapse")) {
                  return false;
                }
              } catch (e) {}
            }
            if (tag !== "BODY" && tag !== "HTML" && typeof el.getClientRects === "function") {
              try {
                if (el.getClientRects().length === 0) return false;
              } catch (e) {}
            }
            return true;
          }

          function isDisabled(el) {
            return el.disabled === true || getAttr(el, "aria-disabled") === "true";
          }

          function isPassword(el) {
            return (el.tagName || "").toUpperCase() === "INPUT" &&
              String(el.type || "").toLowerCase() === "password";
          }

          function roleOf(el) {
            var explicit = clean(getAttr(el, "role")).toLowerCase();
            if (explicit && KNOWN_ROLES[explicit]) return explicit;
            var tag = (el.tagName || "").toUpperCase();
            if (tag === "A" && (el.href || getAttr(el, "href"))) return "link";
            if (tag === "BUTTON") return "button";
            if (tag === "TEXTAREA") return "textbox";
            if (tag === "SELECT") return "combobox";
            if (/^H[1-6]$/.test(tag)) return "heading";
            if (tag === "INPUT") {
              var t = String(el.type || "text").toLowerCase();
              if (t === "button" || t === "submit" || t === "reset") return "button";
              if (t === "checkbox") return "checkbox";
              if (t === "radio") return "radio";
              if (t === "search") return "searchbox";
              return "textbox";
            }
            return null;
          }

          function labelTextFor(el, doc) {
            var labelledBy = clean(getAttr(el, "aria-labelledby"));
            if (labelledBy && doc && doc.getElementById) {
              var ids = labelledBy.split(" ");
              var parts = [];
              for (var i = 0; i < ids.length; i++) {
                var target = doc.getElementById(ids[i]);
                if (target) {
                  var txt = clean(target.innerText || target.textContent || "");
                  if (txt) parts.push(txt);
                }
              }
              if (parts.length) return parts.join(" ");
            }
            var ariaLabel = clean(getAttr(el, "aria-label"));
            if (ariaLabel) return ariaLabel;
            var id = el.id || getAttr(el, "id");
            if (id && doc && doc.querySelector) {
              try {
                var lbl = doc.querySelector('label[for="' + String(id).replace(/"/g, '\\"') + '"]');
                if (lbl) {
                  var lt = clean(lbl.innerText || lbl.textContent || "");
                  if (lt) return lt;
                }
              } catch (e) {}
            }
            var p = el.parentNode;
            while (p && p.nodeType === 1) {
              if ((p.tagName || "").toUpperCase() === "LABEL") {
                var pt = clean(p.innerText || p.textContent || "");
                if (pt) return pt;
                break;
              }
              p = p.parentNode;
            }
            return "";
          }

          function nameOf(el, role, doc) {
            var fromLabel = labelTextFor(el, doc);
            if (fromLabel) return cap(fromLabel, 200);
            var tag = (el.tagName || "").toUpperCase();
            if (tag === "INPUT") {
              var t = String(el.type || "text").toLowerCase();
              if ((t === "button" || t === "submit" || t === "reset") && el.value) {
                return cap(el.value, 200);
              }
              if (el.placeholder) return cap(el.placeholder, 200);
              if (getAttr(el, "placeholder")) return cap(getAttr(el, "placeholder"), 200);
              if (el.title || getAttr(el, "title")) return cap(el.title || getAttr(el, "title"), 200);
              if (el.name || getAttr(el, "name")) return cap(el.name || getAttr(el, "name"), 200);
              return "";
            }
            if (tag === "TEXTAREA" || tag === "SELECT") {
              var ph = el.placeholder || getAttr(el, "placeholder") || el.title || getAttr(el, "title") || el.name || getAttr(el, "name") || "";
              return cap(ph, 200);
            }
            var text = clean(el.innerText || el.textContent || "");
            if (text) return cap(text, 200);
            var title = el.title || getAttr(el, "title") || getAttr(el, "alt") || "";
            return cap(title, 200);
          }

          function hasInteractiveDescendant(el) {
            var children = el.childNodes || [];
            for (var i = 0; i < children.length; i++) {
              var c = children[i];
              if (c.nodeType !== 1) continue;
              var r = roleOf(c);
              if (r && INTERACTIVE_ROLES[r]) return true;
              if (hasInteractiveDescendant(c)) return true;
            }
            return false;
          }

          function formatInteractive(el, role, doc) {
            var name = nameOf(el, role, doc);
            var line = role + (name ? " " + quote(name) : "");
            var tag = (el.tagName || "").toUpperCase();

            if (isPassword(el)) {
              line += " [password]";
            } else if (role === "textbox" || role === "searchbox") {
              var val = el.value != null ? cap(el.value, 120) : "";
              if (val) line += " value=" + quote(val);
            } else if (role === "combobox" && tag === "SELECT") {
              var opts = el.options || [];
              var selIdx = typeof el.selectedIndex === "number" ? el.selectedIndex : -1;
              if (selIdx >= 0 && opts[selIdx]) {
                var selText = cap(opts[selIdx].text || opts[selIdx].textContent || opts[selIdx].value || "", 80);
                if (selText) line += " value=" + quote(selText);
              }
              if (opts.length > 0) {
                var labels = [];
                for (var oi = 0; oi < opts.length && oi < 12; oi++) {
                  var ol = cap(opts[oi].text || opts[oi].textContent || opts[oi].value || "", 40);
                  if (ol) labels.push(ol);
                }
                if (labels.length) line += " options=" + quote(labels.join(" | "));
              }
            }

            if (role === "checkbox" || role === "radio" || role === "switch") {
              if (el.checked === true || getAttr(el, "aria-checked") === "true") {
                line += " [checked]";
              }
            }
            if (getAttr(el, "aria-selected") === "true") {
              line += " [selected]";
            }

            if (isDisabled(el)) {
              line += " [disabled]";
            } else if (refCounter < MAX_REFS) {
              var ref = "e" + (++refCounter);
              refs[ref] = el;
              line += " [ref=" + ref + "]";
            }
            return line;
          }

          function walk(node, doc) {
            if (!node || truncated) return;
            if (node.nodeType === 3) {
              var txt = cap(node.nodeValue || "", 500);
              if (txt) pushLine("text " + quote(txt));
              return;
            }
            if (node.nodeType !== 1) return;

            var tag = (node.tagName || "").toUpperCase();
            if (SKIP_TAGS[tag]) return;
            if (!isVisible(node)) return;

            if (tag === "CANVAS") {
              pushLine('unsupported "canvas"');
              return;
            }
            if (tag === "IFRAME") {
              try {
                var idoc = node.contentDocument;
                if (idoc && idoc.body) {
                  walkChildren(idoc.body, idoc);
                  return;
                }
              } catch (e) {}
              pushLine('unsupported "cross-origin iframe"');
              return;
            }

            var role = roleOf(node);
            if (role && INTERACTIVE_ROLES[role]) {
              pushLine(formatInteractive(node, role, doc));
              return;
            }
            if (role === "heading") {
              if (hasInteractiveDescendant(node)) {
                walkChildren(node, doc);
              } else {
                var htext = cap(node.innerText || node.textContent || "", 300);
                if (htext) pushLine("heading " + quote(htext));
              }
              return;
            }

            if (node.shadowRoot) {
              walkChildren(node.shadowRoot, doc);
            }
            walkChildren(node, doc);
          }

          function walkChildren(parent, doc) {
            var children = parent.childNodes || [];
            for (var i = 0; i < children.length && !truncated; i++) {
              walk(children[i], doc);
            }
          }

          var pageTitle = cap(document.title || "", 300);
          var pageUrl = String((window.location && window.location.href) || document.URL || "");
          pushLine("page " + quote(pageTitle) + (pageUrl ? " " + pageUrl : ""));
          if (document.body) {
            walkChildren(document.body, document);
          }

          return JSON.stringify({
            url: pageUrl,
            title: pageTitle,
            snapshot: lines.join("\n"),
            truncated: truncated
          });
        })()
    """.trimIndent()

    /** Parses the JSON returned by [SNIPPET], enforcing the size cap at the Kotlin trust boundary. */
    fun parse(payload: String, fallbackUrl: String): BrowserSnapshot {
        val json = JSONObject(payload)
        val url = json.optString("url").ifBlank { fallbackUrl }
        val title = json.optString("title")
        val rawSnapshot = json.optString("snapshot")
        val overCap = rawSnapshot.length > MAX_SNAPSHOT_CHARS
        val snapshot = if (overCap) rawSnapshot.take(MAX_SNAPSHOT_CHARS).trimEnd() else rawSnapshot
        val truncated = json.optBoolean("truncated", false) || overCap
        return BrowserSnapshot(
            url = url,
            title = title,
            snapshot = snapshot,
            truncated = truncated,
        )
    }
}
