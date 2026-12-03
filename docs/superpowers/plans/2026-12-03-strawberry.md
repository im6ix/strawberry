# Strawberry Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A phone-only Android AI browsing agent (mini-Mangosteen) whose model searches, visits, and reads web pages on-device via fast-HTTP + WebView, with human-assist for bot challenges.

**Architecture:** A Kotlin agent loop runs OpenAI-style tool calling against the OpenCode Go API. Three tools (`web_search`, `visit`, `find_on_page`) execute on-device; `visit` uses a two-tier fetch engine (OkHttp fast path → offscreen WebView fallback → visible-WebView human assist). UI is a single Compose chat screen with a live activity feed and assist cards.

**Tech Stack:** Kotlin 2.x, Jetpack Compose Material 3, OkHttp 4.12, Jsoup 1.18, SQLite (raw, no Room), Android Keystore. Tests: JUnit + MockWebServer + Robolectric.

**Spec:** `docs/superpowers/specs/2026-12-03-strawberry-design.md`

## Global Constraints

- Package: `ai.strawberry`; project home `~/projects/strawberry`.
- minSdk 24 (Android 7.0), targetSdk latest stable.
- Dependencies limited to: OkHttp, Jsoup, kotlinx-coroutines (prod); JUnit, MockWebServer, Robolectric (test). Nothing else.
- DDG endpoint: `https://lite.duckduckgo.com/lite/?q=` (URL-encoded query), keyless.
- Caps, verbatim: text extraction 12,000 chars; links per page 30; tool calls per run 20; fast-fetch timeout 15s; WebView timeout 20s; search hits 10.
- Theme: Mangosteen palette (bg `#1A1020`, surface `#24172C`, raised `#35243F`, primary `#D34B84`, message bubble `#6A2C91`, accent yellow `#FFC300`, accent teal `#4ECDC4`, text `#E2E2E2`).
- Every task runs `./gradlew test` green before commit; each task = one commit.
- Nothing throws into `AgentLoop`: tool failures become error `ToolResult`s (invariant I5).

## Review Focus

The spec implies these input classes that no individual task's happy-path tests exercise; each is pinned by the listed test.

1. **Malformed model URLs** ("example.com" without scheme, or garbage strings) — `visit` must return an error ToolResult, not crash the run. → Task 9, Step 1 test `visit tool rejects url without scheme`.
2. **Gigantic pages** (e.g. 5MB HTML) — extraction must cap before OOM. → Task 4, Step 1 test `extract caps 5MB synthetic html`.
3. **Truncated tool_call args mid-stream** (connection cut during `arguments` deltas) — parser must never crash; call is dropped with a warning. → Task 2, Step 1 test `partial tool_call stream yields no tool call and no crash`.
4. **DDG anomaly page** (rate-limit/captcha instead of results) — `search` returns empty hits + error note, run continues. → Task 8, Step 1 test `anomaly page returns zero hits and error note`.
5. **Duplicate URL visits in one run** — second `visit(sameUrl)` hits the page cache, no second fetch, same `page_id`. → Task 7, Step 1 test `second fetch of same url hits cache`.

---

### Task 1: Project scaffold + SecurePrefs

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/ai/strawberry/MainActivity.kt` (empty Compose screen), `app/src/main/java/ai/strawberry/settings/SecurePrefs.kt`, `app/src/main/java/ai/strawberry/settings/KeyProvider.kt`
- Test: `app/src/test/java/ai/strawberry/settings/SecurePrefsTest.kt`

**Interfaces:**
- Produces: `interface KeyProvider { fun key(): SecretKey }`; `class SecurePrefs(prefs: SharedPreferences, keys: KeyProvider)` with `fun saveApiKey(k: String)`, `fun apiKey(): String?` — AES/GCM, base64 blob `[iv||ciphertext]`. Later tasks read the key via `SecurePrefs.apiKey()`.

- [ ] **Step 1: Write failing test** — `SecurePrefsTest`: fake `KeyProvider` with an AES key; assert `saveApiKey("sk-go-123")` then `apiKey()` round-trips, and a tampered blob (flip one byte) returns null instead of throwing. Fake `SharedPreferences` via Robolectric or an in-memory impl.
- [ ] **Step 2: Run test, verify fail** — `./gradlew app:testDebugUnitTest --tests '*SecurePrefsTest'` → FAIL (classes missing).
- [ ] **Step 3: Scaffold Gradle/Compose project and implement `SecurePrefs`** — empty `MainActivity` showing a placeholder Compose Text so `assembleDebug` works. Prod `KeystoreKeyProvider` (Android Keystore AES key "strawberry_api") — untested directly, thin.
- [ ] **Step 4: Run test, verify pass** — same command → PASS. Also `./gradlew assembleDebug` succeeds.
- [ ] **Step 5: Commit** — `feat: scaffold + encrypted api key storage`

### Task 2: Chat protocol + GoApiClient with tool-call parsing

**Files:**
- Create: `app/src/main/java/ai/strawberry/net/ChatModels.kt` (`ChatMessage`, `ChatRequest`, `StreamEvent`, `PendingToolCall`, `ChatResult`), `app/src/main/java/ai/strawberry/net/GoApiClient.kt`
- Test: `app/src/test/java/ai/strawberry/net/GoApiClientTest.kt`, fixtures under `app/src/test/resources/stream/`

**Interfaces:**
- Produces: `class GoApiClient(baseUrl: String, apiKey: String)`; `suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult`.
  - `ChatRequest(model: String, messages: List<ChatMessage>, tools: JSONArray)`
  - `sealed StreamEvent { TextDelta(text); ToolCallStart(index); ToolCallArgDelta(index, fragment); Finished }`
  - `ChatResult(content: String, toolCalls: List<PendingToolCall>)`; `PendingToolCall(index: Int, id: String, name: String, args: String)`
  - `ChatMessage(role: String, content: String, toolCallId: String? = null, toolCalls: List<PendingToolCall> = emptyList())`
- Consumes: nothing from earlier tasks beyond the scaffold.

- [ ] **Step 1: Write failing tests** — MockWebServer SSE fixtures:
  - `text streams to deltas and result` — one SSE fixture with content chunks → events in order, `ChatResult.content` joined.
  - `tool call fragments assemble` — SSE fixture with `tool_calls` deltas split mid-JSON (`{"url":"ht` + `tp://x.com"}`) → one `PendingToolCall(args)` that parses as JSON.
  - `partial tool_call stream yields no tool call and no crash` — fixture cut mid-`arguments` → `ChatResult.toolCalls` empty, no exception (Review Focus #3).
- [ ] **Step 2: Run tests, verify fail** — FAIL (classes missing).
- [ ] **Step 3: Implement `GoApiClient`** — OkHttp streaming, OpenAI chat-completions wire format; accumulate `tool_calls` by index; per-provider fallback for `web_search_20250305`-style tools is out of scope (Strawberry always sends its own three schemas).
- [ ] **Step 4: Run tests, verify pass** — PASS.
- [ ] **Step 5: Commit** — `feat: streaming chat client with tool-call parsing`

### Task 3: ToolRegistry + AgentLoop

**Files:**
- Create: `app/src/main/java/ai/strawberry/agent/Tool.kt` (`Tool`, `ToolResult`, `RunContext`, `PageCache`), `app/src/main/java/ai/strawberry/agent/ToolRegistry.kt`, `app/src/main/java/ai/strawberry/agent/AgentLoop.kt`, `app/src/main/java/ai/strawberry/agent/LoopEvents.kt`, `app/src/main/java/ai/strawberry/agent/SystemPrompt.kt`
- Test: `app/src/test/java/ai/strawberry/agent/AgentLoopTest.kt`

**Interfaces:**
- Consumes: `GoApiClient.streamChat`, `ChatMessage`, `PendingToolCall` (Task 2).
- Produces:
  - `interface Tool { val name: String; fun schema(): JSONObject; suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult }`
  - `class RunContext(val cache: PageCache, val emit: (ActivityEvent) -> Unit)`; `PageCache` with `fun get(url: String): ExtractedPage?`, `fun put(page: ExtractedPage): ExtractedPage` (assigns `page_id` "p1","p2",…)
  - `data class ToolResult(val ok: Boolean, val json: JSONObject)` with `companion fun error(msg: String)`
  - `class ToolRegistry(tools: List<Tool>)` — `fun schemas(): JSONArray`, `fun get(name: String): Tool?`
  - `class AgentLoop(client: GoApiClient, registry: ToolRegistry, maxToolCalls: Int = 20)`; `suspend fun run(prompt: String, model: String, emit: (LoopEvent) -> Unit): String` — returns final answer text.
  - `sealed LoopEvent { AnswerDelta(text); ToolStarted(name, args: JSONObject); ToolFinished(result: ToolResult); WrapUpNotice; Done(visitedPages: Int) }`
  - `ActivityEvent` (feed items): `Searching(query)`, `Visiting(url)`, `Stuck(url)`, `Resumed(url)`, `VisitFailed(url, reason)` — emitted through `RunContext.emit`.

- [ ] **Step 1: Write failing tests** — fake `GoApiClient` scripted per-call:
  - `dispatches tool call and loops with result` — call 1 returns a `visit` tool call, fake Tool returns success; call 2 returns final text → loop returns it, tool received the exact args JSON.
  - `enforces step cap` — client always returns tool calls; loop stops at 20 with `WrapUpNotice` emitted at call 19, final forced answer returned, no 21st `streamChat`.
  - `tool exception becomes error result` — fake Tool throws → loop continues, error ToolResult appended to messages (invariant I5).
  - `unknown tool name yields error result` — model hallucinates `browse` → error ToolResult, run continues.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement AgentLoop** — message list seeded with `SystemPrompt.text` (the browsing-assistant prompt from spec §4, verbatim); JSON args parsed leniently (bad JSON → error result); assistant message carries `toolCalls`, tool role messages carry `toolCallId`.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: agent loop with tool registry and step cap`

### Task 4: PageTextExtractor

**Files:**
- Create: `app/src/main/java/ai/strawberry/browse/PageText.kt` (`PageText`, `LinkRef`, `ExtractedPage`), `app/src/main/java/ai/strawberry/browse/PageTextExtractor.kt`
- Test: `app/src/test/java/ai/strawberry/browse/PageTextExtractorTest.kt`, fixtures in `app/src/test/resources/pages/`

**Interfaces:**
- Produces: `object PageTextExtractor { fun extract(html: String, baseUrl: String): PageText }`; `data class PageText(title: String, text: String, links: List<LinkRef>)`; `data class LinkRef(text: String, url: String)`; `data class ExtractedPage(pageId: String, url: String, title: String, text: String, links: List<LinkRef>)`.

- [ ] **Step 1: Write failing tests** — fixtures: an article page with nav/script/boilerplate; tests: `title and body text extracted, nav links excluded from text`; `relative links resolve against baseUrl`; `text capped at 12000 chars`; `links capped at 30`; `extract caps 5MB synthetic html` (Review Focus #2) — one `<p>` of 5MB, returns in <2s with 12k cap, no OOM.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement with Jsoup** — drop `script/style/nav/header/footer`; link dedup by absolute URL; trim, normalize whitespace; cap after extraction (never build a >12k string twice).
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: html text extraction with budgets`

### Task 5: ChallengeDetector

**Files:**
- Create: `app/src/main/java/ai/strawberry/browse/ChallengeDetector.kt`
- Test: `app/src/test/java/ai/strawberry/browse/ChallengeDetectorTest.kt`, fixtures in `app/src/test/resources/challenges/`

**Interfaces:**
- Produces: `class ChallengeDetector { fun inspect(html: String, status: Int): ChallengeVerdict }`; `sealed ChallengeVerdict { object Ok; object EmptyShell; data class Challenge(val reason: String) }` — matches: `cf-chl`, `turnstile`, `Just a moment`, `captcha`, `g-recaptcha`, `Attention Required`, `Access denied` (case-insensitive), status 403/503 → Challenge; body text < 400 chars with >5 `<script>` → EmptyShell.

- [ ] **Step 1: Write failing tests** — fixtures: `cloudflare_wait.html`, `recaptcha.html`, `403 page (status)`, `js_shell.html`, `normal_article.html`; assert each verdict.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement** — marker list + status + empty-shell heuristic as above.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: challenge detection`

### Task 6: FastFetcher

**Files:**
- Create: `app/src/main/java/ai/strawberry/browse/FastFetcher.kt`
- Test: `app/src/test/java/ai/strawberry/browse/FastFetcherTest.kt`

**Interfaces:**
- Produces: `class FastFetcher(client: OkHttpClient = default15s)`; `suspend fun fetch(url: String): FastFetchResult`; `sealed FastFetchResult { data class Html(html: String, status: Int); data class Error(reason: String) }` — mobile UA string pinned: `Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36`.

- [ ] **Step 1: Write failing tests** — MockWebServer: `200 body returned verbatim`; `404 becomes Error`; `server never responds becomes Error within timeout` (MockWebServer no-response + short timeout in test to keep it fast); `malformed url becomes Error` (Review Focus #1, fetch layer).
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement** — single OkHttp GET, follow redirects, read body with a 2MB hard cap.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: fast http fetch tier`

### Task 7: FetchEngine — two-tier routing, assist, page cache

**Files:**
- Create: `app/src/main/java/ai/strawberry/browse/FetchEngine.kt`, `app/src/main/java/ai/strawberry/browse/AssistGateway.kt`
- Test: `app/src/test/java/ai/strawberry/browse/FetchEngineTest.kt`

**Interfaces:**
- Consumes: `FastFetcher` (T6), `ChallengeDetector` (T5), `PageTextExtractor` + `ExtractedPage` (T4).
- Produces:
  - `interface WebViewEngine { suspend fun load(url: String, visible: Boolean): WebViewResult }`; `sealed WebViewResult { data class Extracted(page: ExtractedPage); data class Blocked(reason: String); data class Error(reason: String) }` (Android impl in Task 10; tests use a fake)
  - `interface AssistGateway { suspend fun request(url: String): Boolean }` — true = user cleared the challenge
  - `class FetchEngine(fast: FastFetcher, web: WebViewEngine, detector: ChallengeDetector, cache: PageCache)`; `suspend fun fetch(url: String, onActivity: (ActivityEvent) -> Unit): PageOutcome`; `sealed PageOutcome { data class Extracted(page: ExtractedPage); data class Failed(reason: String) }`

- [ ] **Step 1: Write failing tests** — fake fast/web/assist:
  - `readable fast page skips webview` — fast Html + verdict Ok → Extracted; fake WebViewEngine load count == 0.
  - `challenge routes to webview` — fast verdict Challenge → web.load(url, visible=false).
  - `webview blocked asks assist then reloads visible` — web returns Blocked → onActivity emits `Stuck` → assist.request true → web.load(url, visible=true) → result Extracted, `Resumed` emitted.
  - `assist declined fails the page` — assist false → Failed, run-safe.
  - `fast and web both fail yields Failed`.
  - `second fetch of same url hits cache` (Review Focus #5) — two `fetch(sameUrl)` → one underlying fast call, identical `pageId`.
  - `malformed url never reaches tiers` → Failed (Review Focus #1, engine layer).
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement FetchEngine** — order: cache → URL sanity (`http/https` + host present, else Failed) → fast fetch → detector → text extraction → else webview (visible=false) → detector on its result → assist flow. `PageCache` here is Task 3's class.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: two-tier fetch engine with human assist flow`

### Task 8: DdgSearcher

**Files:**
- Create: `app/src/main/java/ai/strawberry/search/DdgSearcher.kt` (`SearchHit` lives here)
- Test: `app/src/test/java/ai/strawberry/search/DdgSearcherTest.kt`, fixtures `app/src/test/resources/ddg/`

**Interfaces:**
- Produces: `data class SearchHit(title: String, url: String, snippet: String)`; `class DdgSearcher(client: OkHttpClient)`; `suspend fun search(query: String): SearchResult`; `data class SearchResult(hits: List<SearchHit>, note: String? = null)` — empty hits + `note` set on anomaly.

- [ ] **Step 1: Write failing tests** — MockWebServer serving fixtures:
  - `parses up to 10 hits with title url snippet` — real `lite.duckduckgo.com` result-table markup snapshot (one table row per result, `a.result-link`, snippet `td.result-snippet`).
  - `anomaly page returns zero hits and error note` (Review Focus #4) — CF-style fixture → `hits` empty, `note` mentions failure.
  - `blank query encodes safely`.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement** — GET `https://lite.duckduckgo.com/lite/?q=` + encoded query (endpoint injected for tests), Jsoup table walk, dedup by URL, cap 10.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: keyless ddg search seed`

### Task 9: The three tools

**Files:**
- Create: `app/src/main/java/ai/strawberry/tools/WebSearchTool.kt`, `app/src/main/java/ai/strawberry/tools/VisitTool.kt`, `app/src/main/java/ai/strawberry/tools/FindOnPageTool.kt`
- Test: `app/src/test/java/ai/strawberry/tools/ToolsTest.kt`

**Interfaces:**
- Consumes: `Tool`/`RunContext`/`ToolResult` (T3), `FetchEngine` (T7), `DdgSearcher` (T8).
- Produces: three `Tool` impls whose `schema()` JSON matches spec §4 verbatim; `VisitTool` wraps `FetchEngine`, `WebSearchTool` wraps `DdgSearcher`, `FindOnPageTool` reads `RunContext.cache` pages by `page_id`.

- [ ] **Step 1: Write failing tests** — fakes for engine/searcher:
  - `visit tool rejects url without scheme` (Review Focus #1) — `"example.com"` → `ToolResult.ok == false`, message starts `bad url`.
  - `visit returns page_id text and links json` — keys `page_id`, `title`, `text`, `links` (array of `{text,url}`); emits `Visiting`.
  - `visit failure is error result with skip hint`.
  - `web_search returns hits array` — keys `results` array of `{title,url,snippet}`; anomaly → `note` key present.
  - `find_on_page returns matches with context` — cached page with "battery" twice → 2 matches, each `line` + ±1 line context; unknown `page_id` → error result.
  - `find_on_page is case-insensitive`.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement the three tools** — thin adapters; all argument parsing lenient (missing key → error result).
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: web_search visit find_on_page tools`

### Task 10: AndroidWebViewEngine + AssistCoordinator

**Files:**
- Create: `app/src/main/java/ai/strawberry/browse/AndroidWebViewEngine.kt`, `app/src/main/java/ai/strawberry/assist/AssistCoordinator.kt`, `app/src/main/java/ai/strawberry/browse/ExtractionJs.kt`
- Test: `app/src/test/java/ai/strawberry/browse/ExtractionJsTest.kt`, `app/src/test/java/ai/strawberry/assist/AssistCoordinatorTest.kt` (Robolectric)

**Interfaces:**
- Consumes: `WebViewEngine`, `AssistGateway`, `WebViewResult` (T7), `PageTextExtractor` budget logic (T4, for JS-side cap parity).
- Produces: `class AndroidWebViewEngine(context: Context): WebViewEngine` — creates offscreen WebView on demand, injects `ExtractionJs.BRIDGE`, waits `onPageFinished` + 1.5s settle, re-runs detector; `visible=true` variant shown via `AssistCoordinator`. `class AssistCoordinator(engine: AndroidWebViewEngine): AssistGateway` — pauses on a `StateFlow<AssistRequest?>`, resolved when the visible WebView's load lands clean.

- [ ] **Step 1: Write failing tests** — `ExtractionJsTest`: `bridge payload json round-trips` — run `ExtractionJs.SNIPPET` in Rhino (test-only dependency `org.mozilla:rhino`, works on any JDK) with a stub DOM, assert payload has `title`, `text` (≤12k), `links` (≤30). `AssistCoordinatorTest` (Robolectric): `request pauses until assist state set and returns true`, `cancel returns false`.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement** — WebView JS bridge mirrors PageTextExtractor caps; cookies persist because one CookieManager per app; visible assist reuses the same WebView, promoted to a dialog layer.
- [ ] **Step 4: Run tests + manual drill** — unit tests pass; then manual: `adb install`, point at a CF-protected URL, verify Stuck card → tap → dialog → checkbox → run resumes. Record the drill result in the commit message.
- [ ] **Step 5: Commit** — `feat: android webview engine with human assist coordinator`

### Task 11: ChatStore + ChatViewModel

**Files:**
- Create: `app/src/main/java/ai/strawberry/store/ChatStore.kt`, `app/src/main/java/ai/strawberry/ui/ChatViewModel.kt`
- Test: `app/src/test/java/ai/strawberry/store/ChatStoreTest.kt` (Robolectric), `app/src/test/java/ai/strawberry/ui/ChatViewModelTest.kt`

**Interfaces:**
- Consumes: `AgentLoop`/`LoopEvent`/`ActivityEvent` (T3), `SecurePrefs` (T1).
- Produces: `class ChatStore(context: Context)` — SQLiteOpenHelper, `fun saveMessage(chatId: Long, role: String, content: String)`, `fun messages(chatId: Long): List<ChatMessage>`, `fun newChat(): Long`. `class ChatViewModel(...)` exposing `StateFlow<ChatUiState>` with `feed: List<FeedItem>`, `assistRequest: AssistRequest?`, `isRunning: Boolean`, `answer: String`; `fun send(prompt: String)`, `fun stop()`, `fun onAssistTapped()`.

- [ ] **Step 1: Write failing tests** — ChatStore round-trip (Robolectric SQLite). ViewModel with fake AgentLoop: `loop events map to feed items in order`; `stop aborts and feed shows aborted`; `assist request suspends and tap resumes` (loop fake calls assist gateway); `step cap forces done`.
- [ ] **Step 2: Run tests, verify fail.**
- [ ] **Step 3: Implement** — ViewModel owns one `AgentLoop` job; `stop()` cancels it and the assist flow; feed is an ordered event log.
- [ ] **Step 4: Run tests, verify pass.**
- [ ] **Step 5: Commit** — `feat: persistence and view model`

### Task 12: UI + wiring + end-to-end smoke

**Files:**
- Create: `app/src/main/java/ai/strawberry/ui/ChatScreen.kt`, `app/src/main/java/ai/strawberry/ui/ActivityFeed.kt`, `app/src/main/java/ai/strawberry/ui/AssistCard.kt`, `app/src/main/java/ai/strawberry/ui/Theme.kt`, `app/src/main/java/ai/strawberry/ui/ModelPicker.kt`
- Modify: `MainActivity.kt` (full wiring), `AndroidManifest.xml`
- Test: `app/src/test/java/ai/strawberry/ui/FeedItemFormatTest.kt`

**Interfaces:**
- Consumes: everything above. Produces: the shipping app.

- [ ] **Step 1: Write failing test** — `FeedItemFormatTest`: each `ActivityEvent`/`LoopEvent` maps to the exact feed row copy (🔍 Searching "…", 📄 Reading x.com, ⚠ Stuck at x.com — tap to help, ▶ Resumed x.com, ✗ Skipped x.com) — pinned strings.
- [ ] **Step 2: Run test, verify fail.**
- [ ] **Step 3: Implement UI** — Mangosteen palette (constraints above), single screen: thread + feed under the prompt, streaming answer, markdown-lite rendering (copy Mangosteen's), AssistCard opens the assist dialog, model picker lists tool-calling models, Stop cancels. Settings screen: API key (SecurePrefs), model, caps display.
- [ ] **Step 4: Verify** — `./gradlew app:testDebugUnitTest` all green; `./gradlew assembleDebug`.
- [ ] **Step 5: Manual end-to-end smoke (record results in commit msg):** (a) "search the web for rust headless browsers, visit the top 5 and summarize" — expect ≥3 real visits and a cited answer; (b) retail query from spec §1 — expect visits on ≥2 store pages; (c) a CF-protected URL — expect Stuck card → tap → resume; (d) Stop mid-run; (e) no API key entered — friendly error.
- [ ] **Step 6: Commit** — `feat: chat ui, feed, assist card — strawberry v1 complete`
