package ai.strawberry.browse

import org.json.JSONObject

sealed class ActionOutcome {
    data object Ok : ActionOutcome()
    data class Error(val reason: String) : ActionOutcome()
}

/**
 * ES5 JavaScript action runner operating on refs produced by [SnapshotJs].
 * Kept strictly ES5 so Rhino can run the exact same scripts in JVM unit tests.
 */
object BrowserActionJs {

    const val ACTION_SNAPSHOT = "snapshot"
    const val ACTION_CLICK = "click"
    const val ACTION_TYPE = "type"
    const val ACTION_SELECT = "select"
    const val ACTION_CHECK = "check"
    const val ACTION_UNCHECK = "uncheck"
    const val ACTION_PRESS = "press"
    const val ACTION_SCROLL_UP = "scroll_up"
    const val ACTION_SCROLL_DOWN = "scroll_down"
    const val ACTION_SCROLL_TO_BOTTOM = "scroll_to_bottom"
    const val ACTION_BACK = "back"
    const val ACTION_FORWARD = "forward"
    const val ACTION_REFRESH = "refresh"

    val ALL_ACTIONS: List<String> = listOf(
        ACTION_SNAPSHOT,
        ACTION_CLICK,
        ACTION_TYPE,
        ACTION_SELECT,
        ACTION_CHECK,
        ACTION_UNCHECK,
        ACTION_PRESS,
        ACTION_SCROLL_UP,
        ACTION_SCROLL_DOWN,
        ACTION_SCROLL_TO_BOTTOM,
        ACTION_BACK,
        ACTION_FORWARD,
        ACTION_REFRESH,
    )

    fun script(
        action: String,
        ref: String? = null,
        text: String? = null,
        option: String? = null,
    ): String {
        val args = JSONObject()
            .put("action", action)
            .put("ref", ref ?: "")
            .put("text", text ?: "")
            .put("option", option ?: "")
            .toString()

        return """
            (function () {
              var args = $args;
              function ok() { return JSON.stringify({ ok: true }); }
              function fail(msg) { return JSON.stringify({ ok: false, error: String(msg) }); }

              function clean(s) {
                return String(s == null ? "" : s).replace(/\s+/g, " ").trim();
              }
              function getAttr(el, name) {
                return el && el.getAttribute ? el.getAttribute(name) : null;
              }
              function isVisible(el) {
                if (!el || el.nodeType !== 1) return false;
                if (el.isConnected === false) return false;
                if (el.hidden === true) return false;
                if (getAttr(el, "aria-hidden") === "true") return false;
                if (el.style && (el.style.display === "none" || el.style.visibility === "hidden")) return false;
                if (typeof window.getComputedStyle === "function") {
                  try {
                    var cs = window.getComputedStyle(el);
                    if (cs && (cs.display === "none" || cs.visibility === "hidden")) return false;
                  } catch (e) {}
                }
                return true;
              }
              function isDisabled(el) {
                return el.disabled === true || getAttr(el, "aria-disabled") === "true";
              }
              function resolveRef(r) {
                if (!r) return { error: "missing ref" };
                var map = window.${SnapshotJs.REFS_KEY};
                if (!map || !map[r]) {
                  return { error: "unknown or stale ref: " + r + ". Take a new snapshot first." };
                }
                var el = map[r];
                if (!isVisible(el)) {
                  return { error: "element " + r + " is no longer visible. Take a new snapshot first." };
                }
                if (isDisabled(el)) {
                  return { error: "element " + r + " is disabled." };
                }
                if (typeof el.scrollIntoView === "function") {
                  try { el.scrollIntoView({ block: "center", inline: "nearest" }); } catch (e) {}
                }
                return { el: el };
              }
              function fire(el, type) {
                if (!el || typeof el.dispatchEvent !== "function") return;
                try {
                  var ev = typeof Event === "function" ? new Event(type, { bubbles: true }) : { type: type, bubbles: true };
                  el.dispatchEvent(ev);
                } catch (e) {}
              }
              function setNativeValue(el, value) {
                var proto = null;
                var tag = (el.tagName || "").toUpperCase();
                if (tag === "INPUT" && typeof HTMLInputElement !== "undefined") {
                  proto = HTMLInputElement.prototype;
                } else if (tag === "TEXTAREA" && typeof HTMLTextAreaElement !== "undefined") {
                  proto = HTMLTextAreaElement.prototype;
                }
                var desc = proto && Object.getOwnPropertyDescriptor ? Object.getOwnPropertyDescriptor(proto, "value") : null;
                if (desc && typeof desc.set === "function") {
                  desc.set.call(el, value);
                } else {
                  el.value = value;
                }
              }

              var act = args.action;
              if (act === "$ACTION_SCROLL_DOWN") {
                if (typeof window.scrollBy === "function") {
                  window.scrollBy(0, Math.round((window.innerHeight || 800) * 0.85));
                }
                return ok();
              }
              if (act === "$ACTION_SCROLL_UP") {
                if (typeof window.scrollBy === "function") {
                  window.scrollBy(0, -Math.round((window.innerHeight || 800) * 0.85));
                }
                return ok();
              }
              if (act === "$ACTION_SCROLL_TO_BOTTOM") {
                if (typeof window.scrollTo === "function") {
                  var h = (document.body && document.body.scrollHeight) ? document.body.scrollHeight : 0;
                  window.scrollTo(0, h);
                }
                return ok();
              }
              if (act === "$ACTION_CLICK") {
                var r = resolveRef(args.ref);
                if (r.error) return fail(r.error);
                if (typeof r.el.focus === "function") r.el.focus();
                if (typeof r.el.click === "function") r.el.click();
                return ok();
              }
              if (act === "$ACTION_TYPE") {
                var r = resolveRef(args.ref);
                if (r.error) return fail(r.error);
                if (typeof r.el.focus === "function") r.el.focus();
                setNativeValue(r.el, args.text);
                fire(r.el, "input");
                fire(r.el, "change");
                return ok();
              }
              if (act === "$ACTION_SELECT") {
                var r = resolveRef(args.ref);
                if (r.error) return fail(r.error);
                var opts = r.el.options || [];
                var wanted = clean(args.option);
                var wantedLower = wanted.toLowerCase();
                var matched = -1;
                for (var i = 0; i < opts.length; i++) {
                  var oText = clean(opts[i].text || opts[i].textContent || "");
                  var oVal = clean(opts[i].value || "");
                  if (oText === wanted || oVal === wanted) { matched = i; break; }
                }
                if (matched < 0) {
                  for (var j = 0; j < opts.length; j++) {
                    var lt = clean(opts[j].text || opts[j].textContent || "").toLowerCase();
                    var lv = clean(opts[j].value || "").toLowerCase();
                    if (lt === wantedLower || lv === wantedLower) { matched = j; break; }
                  }
                }
                if (matched < 0) return fail("option not found: " + args.option);
                r.el.selectedIndex = matched;
                if (opts[matched].value !== undefined) r.el.value = opts[matched].value;
                fire(r.el, "input");
                fire(r.el, "change");
                return ok();
              }
              if (act === "$ACTION_CHECK" || act === "$ACTION_UNCHECK") {
                var r = resolveRef(args.ref);
                if (r.error) return fail(r.error);
                var want = (act === "$ACTION_CHECK");
                var current = r.el.checked === true || getAttr(r.el, "aria-checked") === "true";
                if (current !== want) {
                  if (typeof r.el.click === "function") r.el.click();
                  var after = r.el.checked === true || getAttr(r.el, "aria-checked") === "true";
                  if (after !== want) {
                    r.el.checked = want;
                    fire(r.el, "input");
                    fire(r.el, "change");
                  }
                }
                return ok();
              }
              if (act === "$ACTION_PRESS") {
                var key = clean(args.option);
                if (!key) return fail("missing key name in option");
                var target = null;
                if (args.ref) {
                  var r = resolveRef(args.ref);
                  if (r.error) return fail(r.error);
                  target = r.el;
                  if (typeof target.focus === "function") target.focus();
                } else {
                  target = document.activeElement || document.body;
                }
                if (!target) return fail("no active element to press key on");
                var keyTypes = ["keydown", "keypress", "keyup"];
                for (var k = 0; k < keyTypes.length; k++) {
                  if (typeof target.dispatchEvent === "function") {
                    try {
                      var ke = typeof KeyboardEvent === "function"
                        ? new KeyboardEvent(keyTypes[k], { key: key, bubbles: true, cancelable: true })
                        : { type: keyTypes[k], key: key, bubbles: true };
                      target.dispatchEvent(ke);
                    } catch (e) {}
                  }
                }
                if (key === "Enter" && target.form && typeof target.form.requestSubmit === "function") {
                  try { target.form.requestSubmit(); } catch (e) {}
                } else if (key === "Enter" && target.form && typeof target.form.submit === "function") {
                  try { target.form.submit(); } catch (e) {}
                }
                return ok();
              }
              return fail("unknown action: " + act);
            })()
        """.trimIndent()
    }

    fun parseOutcome(raw: String?): ActionOutcome {
        if (raw.isNullOrBlank()) return ActionOutcome.Error("action returned no result")
        return runCatching {
            val json = JSONObject(raw)
            if (json.optBoolean("ok", false)) {
                ActionOutcome.Ok
            } else {
                ActionOutcome.Error(json.optString("error").ifBlank { "action failed" })
            }
        }.getOrElse { ActionOutcome.Error("invalid action response") }
    }
}
