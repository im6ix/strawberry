# Strawberry App UI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the missing Compose UI layer for the Strawberry Android app: home, chat, assist, and settings screens wired entirely to the committed real backend, matching the approved design images.

**Architecture:** Single `MainActivity` with plain state navigation (no navigation library). One object graph built in `MainActivity` (`ChatStore`, `SecurePrefs`, `AndroidWebViewEngine`, `AssistCoordinator`, view models) that survives navigation so agent runs keep going when the user moves between screens. Non-visual machinery moves from the sibling Mangosteen repo (`MarkdownText`, `Format`, `ImageStore`, trimmed `ModelCatalog`); every screen is built fresh to the approved images.

**Tech Stack:** Kotlin, Jetpack Compose Material 3, existing OkHttp/Jsoup stack. No new dependencies.

**Spec:** `docs/superpowers/specs/2026-12-04-strawberry-app-ui-design.md`

## Global Constraints

- Approved images at repo root are normative visual references: `palette-preview.png` (home = "01 — Berry & Cream" column only), `chat-preview-refined.png` (chat hierarchy; square stop icon), `composer-text-options.png` (composer = "02 — Borderless", right option), `assist-preview.png`, `settings-menu-preview.png` (settings + long-press message menu). Match layout, spacing, typography, colors, rounded corners, hierarchy, empty space.
- Berry & Cream tokens exactly: background `#121311`, surface `#1C1E1A`, raised `#252821`, text `#F4EBDD`, muted `#B7B0A4`, strawberry `#E56773`, button text `#211416`, leaf `#9DB89B`, border `#34372F`.
- OpenMono everywhere: Regular (body/Markdown/detail), Medium (chat titles, emphasis), SemiBold (wordmark, headings, buttons). TTFs from `OpenMonoAll.zip` at repo root; monospace fallback.
- Real backend only: no demo, simulated, or fabricated state anywhere. The run, feed, answers, assist WebView, history, and key storage are all real.
- Multi-turn context: stored user/assistant turns thread through every run; tool traffic is never stored or shown as chat.
- Attachments are images only; they ride the current turn and history turns as OpenAI `image_url` parts; non-vision model gets a heads-up before send, never a silent failure.
- Destructive actions (message delete, clear history) require explicit confirmation.
- House test stack: JUnit + Robolectric + MockWebServer, per-file tests under `app/src/test/java/ai/strawberry/…` mirroring the main tree. No new dependencies. minSdk 24.
- Stop semantics per FR14: Stop/Cancel run aborts cleanly, including while waiting for assist.

## Review Focus

- **Context loss on follow-up:** second send in a chat must include prior turns — pinned by Task 4's MockWebServer history assertions and Task 5's `ChatViewModel` history test.
- **Destructive without confirm:** message delete and clear history must gate on confirmation — pinned by Task 7 and Task 8 confirm-gate tests.
- **Run killed by navigation:** leaving chat mid-run and returning must keep the run and feed alive — pinned by Task 5 (view models owned by the activity graph, not the screen) and Task 9's navigation smoke.
- **Schema migration wipes installs:** v1→v2 must `ALTER TABLE`, never recreate — pinned by Task 2's migration test.
- **Vision silent failure:** attachments to a non-vision model must be surfaced before send — pinned by Task 3's `visionSupported` tests and Task 7's heads-up.

---

### Task 1: Theme, Fonts, Navigation Shell

**Files:**
- Create: `app/src/main/res/font/openmono_regular.ttf`, `openmono_medium.ttf`, `openmono_semibold.ttf` (extract from `OpenMonoAll.zip`)
- Create: `app/src/main/java/ai/strawberry/ui/theme/Type.kt`
- Create: `app/src/main/java/ai/strawberry/ui/theme/Theme.kt`
- Modify: `app/src/main/java/ai/strawberry/MainActivity.kt`
- Test: `app/src/test/java/ai/strawberry/ui/theme/ThemeTest.kt`

**Interfaces:**
- Produces: `StrawberryTheme(content: @Composable () -> Unit)` — fixed dark scheme, no dynamic color.
- Produces: `enum class Screen { Home, Chat, Assist, Settings }` + `MainActivity` holding `mutableStateOf(Screen.Home)` with stub composables `HomeScreen()`, `ChatScreen()`, `AssistScreen()`, `SettingsScreen()` in their files (Task 6-8 replace the stubs).

- [ ] **Step 1: Write failing theme tests**

`ThemeTest` (plain JUnit — `strawberryColorScheme()` is a pure function): assert background `0xFF121311`, surface `0xFF1C1E1A`, surfaceContainerHigh `0xFF252821`, onSurface `0xFFF4EBDD`, onSurfaceVariant `0xFFB7B0A4`, primary `0xFFE56773`, onPrimary `0xFF211416`, tertiary `0xFF9DB89B`, outlineVariant `0xFF34372F`; assert `openMono` FontFamily has three entries and the three TTF resources exist under `res/font/`.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.theme.ThemeTest'`
Expected: FAIL — `strawberryColorScheme`/`openMono` undefined, fonts missing.

- [ ] **Step 3: Extract fonts, implement Type.kt + Theme.kt**

Extract `OpenMono-Regular.ttf`, `OpenMono-Medium.ttf`, `OpenMono-SemiBold.ttf` from `OpenMonoAll.zip` (path `OpenMono-1.001/ttf/…`) into `app/src/main/res/font/` with lowercase resource names; copy `OpenMono-1.001/OFL.txt` to `docs/OFL-OpenMono.txt`. `Type.kt`: load the three fonts, `openMono` FontFamily, Material3 `Typography` with OpenMono styles. `Theme.kt`: `strawberryColorScheme(): ColorScheme` mapping per Global Constraints, `StrawberryTheme` wrapping `MaterialTheme(colorScheme = strawberryColorScheme(), typography = StrawberryTypography)`.

- [ ] **Step 4: Replace MainActivity placeholder with the navigation shell**

`MainActivity` renders `StrawberryTheme { … }`, a `Screen` enum state, and the four stub composables (each a centered `Text("Home"/"Chat"/"Assist"/"Settings")` for now). No object graph yet — Task 5 adds it.

- [ ] **Step 5: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.theme.ThemeTest'` → PASS; `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL.

```bash
git add app/src/main/res/font app/src/main/java/ai/strawberry/ui/theme app/src/main/java/ai/strawberry/MainActivity.kt app/src/test/java/ai/strawberry/ui/theme docs/OFL-OpenMono.txt
git commit -m "feat: berry and cream theme with openmono and navigation shell"
```

### Task 2: ChatStore v2 — Attachments, Summaries, Clear All

**Files:**
- Modify: `app/src/main/java/ai/strawberry/store/ChatStore.kt`
- Test: `app/src/test/java/ai/strawberry/store/ChatStoreTest.kt` (extend)

**Interfaces:**
- Produces: `data class StoredMessage(val role: String, val content: String, val attachmentPath: String? = null, val attachmentMime: String? = null)` (in ChatStore.kt).
- Produces: `data class ChatSummary(val id: Long, val createdAt: Long, val title: String, val preview: String, val sourceCount: Int, val answered: Boolean)`.
- Produces: `messages(chatId): List<StoredMessage>` (replaces the old `List<ChatMessage>` — update every caller; grep first), `saveMessage(chatId, role, content, attachmentPath: String? = null, attachmentMime: String? = null)`, `summaries(): List<ChatSummary>` (newest first), `clearAll()`.
- Produces: DB version 2 with `onUpgrade` doing `ALTER TABLE messages ADD COLUMN attachment_path TEXT` / `ADD COLUMN attachment_mime TEXT`.

- [ ] **Step 1: Write failing store tests**

Extend `ChatStoreTest`: (a) migration — open a v1 database fixture (raw SQLite file created with the v1 schema + one row), open with `ChatStore`, assert the row survives with null attachment fields; (b) `summaries()` — chats with a user-only chat (title = first user message, preview empty, answered=false), a completed chat (preview = last assistant message, answered=true, sourceCount = count of `http(s)://` occurrences in assistant content), newest-first order; (c) `clearAll()` empties both tables; (d) `saveMessage` with attachment round-trips path+mime.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.store.ChatStoreTest'`
Expected: FAIL — `summaries`/`clearAll`/attachment columns undefined.

- [ ] **Step 3: Implement schema v2 and the new APIs**

`summaries()` in one pass: for each chat, first user message → title, last assistant message → preview, answered = any assistant message exists, sourceCount = total regex matches of `https?://` in assistant contents. `clearAll()` deletes rows from both tables. Keep the raw-SQLite house style of the existing file.

- [ ] **Step 4: Update callers of the old `messages()` return type**

Grep every caller of `messages(`; map `StoredMessage` where `ChatMessage` was consumed. No behavior change beyond the added fields.

- [ ] **Step 5: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS (whole suite).

```bash
git add app/src/main/java/ai/strawberry/store/ChatStore.kt app/src/test/java/ai/strawberry/store/ChatStoreTest.kt
git commit -m "feat: chat store v2 with attachments summaries and clear"
```

### Task 3: Model Catalog, ChatMessage Images, Wire Encoding

**Files:**
- Create: `app/src/main/java/ai/strawberry/net/ModelCatalog.kt` (moved from Mangosteen `net/ModelCatalog.kt`, trimmed)
- Modify: `app/src/main/java/ai/strawberry/net/ChatModels.kt`
- Modify: `app/src/main/java/ai/strawberry/net/GoApiClient.kt`
- Test: `app/src/test/java/ai/strawberry/net/ModelCatalogTest.kt`, extend `GoApiClientTest`

**Interfaces:**
- Produces: `data class ModelInfo(val id: String, val display: String, val context: Int, val vision: Boolean)`; `object ModelCatalog` with `DEFAULT_MODEL = "deepseek-v4.1-flash"`, `FALLBACK: List<String>`, `fun sorted(ids): List<ModelInfo>` (FAVORITES first, then id), `fun prettify(id): String`, `fun contextWindow(id): Int`, `fun visionSupported(id): Boolean`. Port the display names, FAVORITES, FALLBACK, and CONTEXT map from Mangosteen; drop protocol-family logic.
- Produces: `ChatMessage(role, content, toolCallId = null, toolCalls = emptyList(), images: List<String> = emptyList())` — images are base64 JPEG payloads.
- Produces: `GoApiClient` request encoding — when `images` is non-empty, `content` becomes a JSON array `[{type:"text",text:…},{type:"image_url",image_url:{url:"data:image/jpeg;base64,…"}}]`; otherwise the plain string as today.

- [ ] **Step 1: Write failing catalog + encoding tests**

`ModelCatalogTest`: `prettify("deepseek-v4.1-flash") == "DeepSeek V4.1 Flash"`, `sorted(FALLBACK)` puts FAVORITES first, `visionSupported("gpt-5.6-luna")` true and `visionSupported("deepseek-v4-flash")` false. `GoApiClientTest` extension against MockWebServer: a request whose user message has 2 images produces a `content` array with one text part and two `image_url` parts in order; a request without images keeps plain-string `content`.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.net.*'`
Expected: FAIL — `ModelCatalog` missing, images field undefined.

- [ ] **Step 3: Implement catalog + encoding**

Copy Mangosteen's `ModelCatalog.kt` into `ai.strawberry.net`, trim per Interfaces, keep the doc comments. Add `images` to `ChatMessage` and the parts-array branch in `ChatMessage.toJson()`.

- [ ] **Step 4: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.net.*'` → PASS.

```bash
git add app/src/main/java/ai/strawberry/net app/src/test/java/ai/strawberry/net
git commit -m "feat: model catalog and multimodal message encoding"
```

### Task 4: AgentLoop Context — History and Images Threading

**Files:**
- Modify: `app/src/main/java/ai/strawberry/agent/AgentLoop.kt`
- Test: `app/src/test/java/ai/strawberry/agent/AgentLoopTest.kt` (extend)

**Interfaces:**
- Produces: `AgentLoop.run(model: String, turn: ChatMessage, history: List<ChatMessage>, emit: (LoopEvent) -> Unit): String` — request messages = `[system] + history + [turn]`; `turn.role == "user"`, `turn.images` ride its own encoding from Task 3. (Replaces the old `run(prompt, model, emit)` — update the `AgentRunner` fun interface in `ui/ChatViewModel.kt` to match, and its callers/tests.)

- [ ] **Step 1: Write failing loop tests**

Against the existing MockWebServer/fake-client pattern in `AgentLoopTest`: (a) with history `[user "earlier", assistant "answer"]`, the first captured request contains both turns between the system prompt and the new user turn, in order; (b) with `turn.images = ["AAAA", "BBBB"]`, the request's user `content` is the parts array from Task 3; (c) plain no-history run unchanged (regression); (d) history images are encoded the same way.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.agent.AgentLoopTest'`
Expected: FAIL — new signature undefined.

- [ ] **Step 3: Implement the new run signature**

Messages init: system, then `history`, then `turn`. Everything else in the loop is untouched. Update `AgentRunner` in `ChatViewModel` to `fun interface AgentRunner { suspend fun run(model: String, turn: ChatMessage, history: List<ChatMessage>, emit: (LoopEvent) -> Unit): String }` and fix compile (ChatViewModel passes placeholder empty history for now — Task 5 finishes it).

- [ ] **Step 4: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS (whole suite).

```bash
git add app/src/main/java/ai/strawberry/agent app/src/main/java/ai/strawberry/ui/ChatViewModel.kt app/src/test/java/ai/strawberry/agent/AgentLoopTest.kt
git commit -m "feat: agent loop threads conversation history"
```

### Task 5: ChatViewModel Extensions, Assist Adapter, App Graph

**Files:**
- Modify: `app/src/main/java/ai/strawberry/ui/ChatViewModel.kt`
- Create: `app/src/main/java/ai/strawberry/ui/ImageStore.kt` (moved from Mangosteen, package `ai.strawberry.ui` — needed here for history-image encoding)
- Create: `app/src/main/java/ai/strawberry/ui/AssistSessionImpl.kt`
- Modify: `app/src/main/java/ai/strawberry/MainActivity.kt`
- Test: `app/src/test/java/ai/strawberry/ui/ChatViewModelTest.kt` (extend), create `AssistSessionImplTest.kt`

**Interfaces:**
- Consumes: Task 2 store APIs, Task 4 `AgentRunner` signature, `AssistCoordinator.request/onAssistTapped/cancel`.
- Produces: `ChatViewModel.send(prompt: String, images: List<String> = emptyList())` — builds `history` from `store.messages(chatId)` (user/assistant only, attachment paths encoded via `ImageStore.base64`), saves the user message (with attachment path/mime when a single attached image is passed — see Step 3), runs with the chat's model.
- Produces: `ChatViewModel.open(chatId: Long)` — loads transcript into state without starting a run; `ChatUiState` gains `transcript: List<StoredMessage> = emptyList()` and `modelId: String = ModelCatalog.DEFAULT_MODEL`.
- Produces: `AssistSessionImpl(engine: AndroidWebViewEngine, coordinator: AssistCoordinator) : AssistSession` — `pending` = coordinator's request flow, `onAssistTapped`/`cancel` delegate; also implements the `AssistGateway` suspend `request(url)` by delegating to the coordinator.
- Produces: `MainActivity` object graph — constructs `ChatStore`, `KeyProvider`+`SecurePrefs`, `AndroidWebViewEngine`, `AssistCoordinator`, `FetchEngine` (existing wiring per its constructor), `ToolRegistry` with `WebSearchTool`/`VisitTool`/`FindOnPageTool`, `AgentLoop` factory per send (fresh loop + `PageCache` each run, per the existing comment), `ChatViewModel`, `ChatsViewModel`, `SettingsViewModel` (constructed in Tasks 6/8 — here only `ChatViewModel` + session). View models live at activity scope: they must survive screen changes.

- [ ] **Step 1: Write failing view-model tests**

Extend `ChatViewModelTest` with the existing fake-store/fake-runner style: (a) second `send` passes the first turn's user+assistant messages as history to the runner (fake runner captures args); (b) `open(chatId)` populates `transcript` from the store and does not flip `isRunning`; (c) `send` with attachment path saves the user message with path+mime; (d) assist tap/cancel delegate through `AssistSessionImpl` (separate small test with a fake coordinator).

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.*'`
Expected: FAIL — `open`/images/history wiring undefined.

- [ ] **Step 3: Implement extensions and the graph**

`send` resolves attachments: the composer (Task 7) will pass picked images as `List<Pair<path, mime>>`-carrying state — in the view model, signature `send(prompt: String, attachments: List<StoredAttachment> = emptyList())` with `data class StoredAttachment(val path: String, val mime: String)`; images for the wire = `ImageStore.base64(path)`, stored message = prompt with first attachment's path/mime (single-image v1 per spec §12; extra chips beyond one are refused in the UI). History images likewise encoded from `StoredMessage.attachmentPath` when present. `MainActivity` graph per Interfaces; the `GoApiClient` endpoint constant is `https://opencode.ai/zen/go/v1/chat/completions` (Mangosteen's `BASE = "https://opencode.ai/zen/go/v1"` + `/chat/completions`; Strawberry's client takes the full endpoint URL, per `GoApiClientTest`). Also produce `fun setModel(id: String)` on `ChatViewModel` (Task 7's picker calls it).

- [ ] **Step 4: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS.

```bash
git add app/src/main/java/ai/strawberry/ui app/src/main/java/ai/strawberry/MainActivity.kt app/src/test/java/ai/strawberry/ui
git commit -m "feat: chat view model context and app object graph"
```

### Task 6: Home Screen

**Files:**
- Create: `app/src/main/java/ai/strawberry/ui/ChatsViewModel.kt`
- Create: `app/src/main/java/ai/strawberry/ui/Format.kt` (moved from Mangosteen, package `ai.strawberry.ui`)
- Modify: `app/src/main/java/ai/strawberry/ui/HomeScreen.kt` (replace stub; keep the stub composable files from Task 1)
- Test: `app/src/test/java/ai/strawberry/ui/HomeScreenTest.kt`

**Interfaces:**
- Consumes: Task 2 `summaries()`, Task 1 theme/typography, Task 5 graph (`MainActivity` passes `ChatsViewModel` + navigation callbacks into the composable).
- Produces: `ChatsViewModel(store: ChatStore, scope: CoroutineScope)` exposing `summaries: StateFlow<List<ChatSummary>>`, `displayName: StateFlow<String>` (read from `SharedPreferences("strawberry_prefs")` key `"display_name"` — the same key Task 8's `SettingsViewModel` writes), and `fun refresh()`.
- Produces: `HomeScreen(vm: ChatsViewModel, onNewChat: () -> Unit, onOpenChat: (Long) -> Unit, onSettings: () -> Unit)` matching `palette-preview.png` "01 — Berry & Cream" column: wordmark, strawberry `+ New chat`, `RECENT CHATS` label, card stack (title, one-line preview, relative time, `N sources`, green dot when answered, chevron), account bar (avatar, `displayName`, `Account & settings`, gear).

- [ ] **Step 1: Write failing home tests**

Robolectric Compose test: with a fake store returning two summaries, the screen shows both titles, the `+ New chat` button, the account bar, and clicking a card invokes `onOpenChat(id)`; `ChatsViewModelTest` (plain) — `refresh()` reloads from store after a new chat.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.HomeScreenTest'`
Expected: FAIL — screen renders the stub.

- [ ] **Step 3: Implement ChatsViewModel + HomeScreen to the reference**

View the approved `palette-preview.png` first; match its Berry & Cream column exactly (layout, spacing, typography, rounded corners, empty space). `relativeTime` for timestamps (controller-amended copy: `Xm ago` minute bucket, calendar-`Yesterday` for the day before today, same-day clock time, older `EEE`/`MMM d` — matching the reference's `2m ago`/`Yesterday`/`Mon`); `plainText`-truncated preview from the moved `Format.kt`.

- [ ] **Step 4: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS.

```bash
git add app/src/main/java/ai/strawberry/ui app/src/test/java/ai/strawberry/ui
git commit -m "feat: home screen with recent chats"
```

### Task 7: Chat Screen — Transcript, Feed, Composer, Message Menu

**Files:**
- Create: `app/src/main/java/ai/strawberry/ui/MarkdownText.kt` (moved from Mangosteen, package `ai.strawberry.ui`)
- Modify: `app/src/main/java/ai/strawberry/ui/ChatScreen.kt` (replace stub)
- Test: `app/src/test/java/ai/strawberry/ui/ChatScreenTest.kt`, `MarkdownTextTest.kt`

**Interfaces:**
- Consumes: Task 5 `ChatViewModel` (`ChatUiState`: transcript, feed, isRunning, answer, assistRequest, modelId), Task 3 catalog (picker), Task 1 theme.
- Produces: `ChatScreen(vm: ChatViewModel, onBack: () -> Unit, onNewChat: () -> Unit, onAssist: () -> Unit)` matching `chat-preview-refined.png` + `composer-text-options.png` "02 — Borderless".
- Produces: stage mapping for the compact status strip — `ToolStarted(web_search) → "Searching the web"`, `ToolStarted(visit) → "Opening pages"`, `ToolStarted(find_on_page) → "Reading sources"`, completed `visit` with no other tool active → "Comparing findings", first `AnswerDelta` → "Preparing answer", otherwise "Thinking"; `Stopped` when not running and feed aborted.
- Produces: attachment flow — paperclip → `rememberLauncherForActivityResult(PickVisualMedia)` → `ImageStore.save` → one chip (name + remove) → `send(prompt, attachments)`.
- Produces: message menu on user rows — long-press or the row's actions button opens `DropdownMenu` (Edit = fills composer, Copy = clipboard, Share = system share sheet, Delete = strawberry-red, separated, opens confirm dialog; confirm deletes exactly that message via a new `ChatViewModel.deleteMessage(chatId, role, content)` call-through to a store delete).

- [ ] **Step 1: Write failing chat tests**

`MarkdownTextTest` (plain JUnit, parser is internal): `parseMarkdown` handles heading/bullet/quote/fenced-code/link/bold. `ChatScreenTest` (Robolectric Compose): with a fake `ChatViewModel` state — transcript shows user row right-aligned and answer via `MarkdownText`; running state shows the stage label + pulsing dot + six segments; feed rows render; stuck card click invokes `onAssist`; composer send with text invokes `vm.send`; stop button shows the filled rounded square; long-press a user row opens the menu; delete opens the confirm dialog and only `vm.deleteMessage` fires on confirm.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.ChatScreenTest'`
Expected: FAIL — stub screen.

- [ ] **Step 3: Move MarkdownText from Mangosteen**

Copy `~/projects/mangosteen/app/src/main/java/ai/opencode/mangosteen/ui/MarkdownText.kt` into `ai.strawberry.ui`, package rename only, no visual edits — it takes all colors from the color scheme. (`Format.kt` moved in Task 6; `ImageStore.kt` already moved in Task 5.)

- [ ] **Step 4: Implement ChatScreen to the references**

View `chat-preview-refined.png` and `composer-text-options.png` first. Header (back, `Chat`, new-chat); transcript column; compact unboxed status strip with six segments; full-width answer (never a bubble/card); plain feed with vertical guide, green done dots / red current, elapsed time (run start to now), visited count; stuck card ("tap to help"); borderless composer — one top divider, multiline `TextField`, paperclip, compact model picker showing the active model (opens a small dropdown of `ModelCatalog.sorted(FALLBACK)`), send/stop per the reference. Non-vision model + attachment → heads-up dialog before send. Per-chat model via `vm.state.modelId`; expose `vm.setModel(id)`.

- [ ] **Step 5: Add deleteMessage to the view model + store**

`ChatViewModel.deleteMessage(chatId, role, content)` → `store.deleteMessage(chatId, role, content)` (new store method: deletes the first matching row by ascending id — lowest id wins on duplicate prompts; write its store test alongside).

- [ ] **Step 6: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS.

```bash
git add app/src/main/java/ai/strawberry/ui app/src/main/java/ai/strawberry/store/ChatStore.kt app/src/test/java/ai/strawberry
git commit -m "feat: chat screen with markdown feed composer and message menu"
```

### Task 8: Assist + Settings Screens

**Files:**
- Modify: `app/src/main/java/ai/strawberry/ui/AssistScreen.kt` (replace stub)
- Create: `app/src/main/java/ai/strawberry/ui/SettingsViewModel.kt`
- Modify: `app/src/main/java/ai/strawberry/ui/SettingsScreen.kt` (replace stub)
- Test: `app/src/test/java/ai/strawberry/ui/AssistScreenTest.kt`, `SettingsScreenTest.kt`

**Interfaces:**
- Consumes: Task 5 graph (`AssistCoordinator.request: StateFlow<AssistRequest?>`, `AndroidWebViewEngine.webView()`, `ChatViewModel.stop()`), `SecurePrefs`, Task 2 `clearAll()`/`summaries().size`, Task 3 catalog.
- Produces: `AssistScreen(coordinator: AssistCoordinator, onStop: () -> Unit, onBack: () -> Unit)` per `assist-preview.png`: `Help needed` title, `Agent paused` status, dark browser chrome around `AndroidView(factory = { engine.webView() })`, `Continue` fallback (re-attaches and polls — the coordinator auto-resumes), `Cancel run` → `ChatViewModel.stop()`.
- Produces: `SettingsViewModel(prefs: SharedPreferences, secure: SecurePrefs, store: ChatStore)` — `displayName`, `defaultModelId`, `hasApiKey`, `chatCount`, `fun saveApiKey(k)`, `fun setDisplayName(n)`, `fun setDefaultModel(id)`, `fun clearHistory()`.
- Produces: `SettingsScreen(vm: SettingsViewModel, onBack: () -> Unit)` per `settings-menu-preview.png`: grouped rows — Agent (masked key editor with show/hide, default model picker), Appearance (`Berry & Cream`, dark), Storage & privacy (chat count, strawberry `Clear chat history` with confirm → `vm.clearHistory()`), About (version, OpenMono OFL note).

- [ ] **Step 1: Write failing screen tests**

Robolectric Compose: assist — title/status render, chrome present, `Cancel run` invokes `onStop`, back invokes `onBack` (fake coordinator state). Settings — grouped headers (Agent, Appearance, Storage & privacy, About), masked key field, clear-history opens a confirm dialog and only confirms call `vm.clearHistory()`, model picker lists catalog names. `SettingsViewModelTest` (plain, fake prefs/secure/store): save/read round-trips; `clearHistory` empties the store.

- [ ] **Step 2: Run and confirm failure**

Run: `./gradlew :app:testDebugUnitTest --tests 'ai.strawberry.ui.AssistScreenTest' --tests 'ai.strawberry.ui.SettingsScreenTest'`
Expected: FAIL — stubs.

- [ ] **Step 3: Implement both screens to the references**

View `assist-preview.png` and `settings-menu-preview.png` first. Assist hosts the engine's real WebView — never a mock page; no auto-solve anything. Settings edits are real (key via `SecurePrefs`, name via plain prefs); secrets render masked by default with an accessible show/hide.

- [ ] **Step 4: Verify and commit**

Run: `./gradlew :app:testDebugUnitTest` → PASS.

```bash
git add app/src/main/java/ai/strawberry/ui app/src/test/java/ai/strawberry/ui
git commit -m "feat: assist and settings screens"
```

### Task 9: Whole-App Verification and Design Artifacts

**Files:**
- Modify: only files needed to fix discovered defects
- Test: `app/src/test/java/ai/strawberry/AppFlowTest.kt`

**Interfaces:**
- Consumes: everything from Tasks 1–8.

- [ ] **Step 1: Write the failing end-to-end navigation test**

Robolectric: launch `MainActivity` with the real graph (fake network boundary where the loop would call out — the graph's `GoApiClient` may point at a no-op fake via the existing factory seam); home renders summaries; `+ New chat` → chat; back → home; card → chat with transcript; settings from home and back; assist screen reachable via a pending request state; and a run started in chat keeps its feed when navigating home and back (view models are activity-scoped — assert the same `ChatViewModel` instance state survives).

- [ ] **Step 2: Run and confirm failure, then fix the gaps**

Run: `./gradlew :app:testDebugUnitTest` → fix until PASS.

- [ ] **Step 3: Build and verify no new dependencies**

Run: `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL; `git diff main -- app/build.gradle.kts gradle/` shows no dependency additions.

- [ ] **Step 4: Visual check against the five approved images**

Overlay each screen against its PNG at phone width; fix any layout/spacing/color deviations found. Record the comparison in the task report.

- [ ] **Step 5: Commit design artifacts and finish**

```bash
git add docs palette-preview.png chat-preview-refined.png composer-text-options.png assist-preview.png settings-menu-preview.png
git commit -m "test: verify app flows and record approved design references"
```
