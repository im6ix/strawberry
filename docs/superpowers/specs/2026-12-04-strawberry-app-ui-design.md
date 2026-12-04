# Strawberry App UI — Design Spec

**Date:** 2026-12-04
**Status:** Approved in conversation; pending written review
**Project home:** `~/projects/strawberry`
**Builds on:** `2026-12-03-strawberry-design.md` (app architecture, committed backend)
**Visual reference:** the five approved PNGs at the repo root (normative — see §2)

## 1. Purpose

Strawberry is a phone-only AI **chatbot agent** whose differentiating superpower is real on-device browsing: it searches, opens, and reads the web, and answers with citations. The backend (agent loop, two-tier browsing engine, human assist, persistence, secure key storage) is committed and tested; the entire Compose UI layer is missing (`MainActivity` renders a placeholder `Text`). This spec defines that UI layer: four screens matching the approved visual design, wired entirely to the real backend — no demo or simulated state anywhere.

Strawberry is used as a normal chatbot: conversations are multi-turn with full context, prompts may carry image attachments, and the browsing tools are available to the model on every turn rather than gating the app into a search-only mode.

## 2. Approved visual references

These images are normative. Match layout, spacing, typography, colors, rounded corners, component hierarchy, and empty space; do not substitute a new design.

| File | Governs |
|---|---|
| `palette-preview.png` | Home screen — the **"01 — Berry & Cream"** column only; other columns are rejected alternatives |
| `chat-preview-refined.png` | Chat hierarchy: simple header, compact unboxed status with segments, full-width Markdown answer, plain activity feed, square stop icon |
| `composer-text-options.png` | Composer — the **"02 — Borderless"** option on the right: one subtle top divider, no outer card, no divider between input and controls |
| `assist-preview.png` | Human verification screen |
| `settings-menu-preview.png` | Settings + long-press message menu |

## 3. Theme

One fixed dark scheme; no light mode, no dynamic color.

| Berry & Cream token | Hex | Material3 role |
|---|---|---|
| Background | `#121311` | `background` |
| Surface | `#1C1E1A` | `surface`, `surfaceContainer` |
| Raised | `#252821` | `surfaceContainerHigh` (code blocks, hover states) |
| Text | `#F4EBDD` | `onSurface` |
| Muted | `#B7B0A4` | `onSurfaceVariant` |
| Strawberry | `#E56773` | `primary` |
| Button text | `#211416` | `onPrimary` |
| Leaf | `#9DB89B` | `tertiary` (markdown links, source indicators) |
| Border | `#34372F` | `outlineVariant` (dividers, rules, borders) |

Typography: OpenMono everywhere. `OpenMono-Regular/Medium/SemiBold.ttf` (from `OpenMonoAll.zip`) into `res/font/`; Regular = body/Markdown/settings detail, Medium = chat titles and emphasis, SemiBold = wordmark, headings, buttons. Monospace fallback.

## 4. Architecture

Single-activity, four Compose screens, plain state navigation (no navigation library, no new dependencies — NFR7). One process-wide object graph built in `MainActivity`:

- `ChatStore` (SQLite), `SecurePrefs` (Keystore), `AndroidWebViewEngine`, `AssistCoordinator`
- `AssistSessionImpl` — small adapter making `AssistCoordinator` match the `AssistSession` interface `ChatViewModel` already expects (`pending` = coordinator's request flow)
- View models: existing `ChatViewModel` (extended, §7); new `ChatsViewModel` (home) and `SettingsViewModel` (settings)

The agent run, the shared WebView, and the assist coordinator survive navigation — home and back during a run must not kill it. This is why the app is not multi-activity like Mangosteen.

### Moved machinery (from Mangosteen — non-visual, theme-adapting)

| What | Notes |
|---|---|
| `ui/MarkdownText.kt` | Near-verbatim; all colors come from `colorScheme`, renders as Strawberry under this theme. Full-width answer document, never bubbles |
| `ui/Format.kt` | `relativeTime`, `clockTime`, `formatCount`, `plainText` |
| `ui/ImageStore.kt` | Downscaled image copies into app storage + base64 |
| `net/ModelCatalog.kt` | Trimmed: display names, favorites ordering, context windows, `visionSupported`; protocol-family logic dropped (Strawberry speaks only `/chat/completions`) |

Not moved: every screen, sheet, bubble model, theme palette, `Common.kt` atoms, `ReasoningTimer` (Strawberry streams no reasoning). Strawberry's screens are built to the approved images, not restyled Mangosteen screens.

## 5. Home screen

Per `palette-preview.png`: lowercase `strawberry` wordmark; strawberry-red `+ New chat` button → fresh empty chat; muted `RECENT CHATS` label; scrollable card stack; full-width account bar → settings.

Each card, from a new `ChatStore.summaries()`: title = first user message (`plainText`, truncated), one-line preview = last assistant message, relative timestamp (`relativeTime(created_at)`), source count = number of http(s) links across the chat's assistant messages, green dot when the chat has ≥1 stored answer, chevron. Tapping a card opens that chat's transcript.

Account bar: avatar, display name (from plain SharedPreferences — non-secret), `Account & settings` subtitle, gear → settings.

## 6. Chat screen

Per `chat-preview-refined.png` + `composer-text-options.png`:

- **Header:** back → home, `Chat` title, new-chat button → fresh chat.
- **Transcript:** stored messages above the live run. User prompts compact and right-aligned; attached images render as thumbnails on the user row. Agent output is a full-width `MarkdownText` document — no bubble, no card.
- **Compact status strip** (above the answer, unboxed, while running): current-stage label + pulsing dot + six short segments, mapped from live events — `web_search` started → "Searching the web", `visit` started → "Opening pages", `find_on_page` started → "Reading sources", a completed `visit` while no other tool is active → "Comparing findings", first `AnswerDelta` → "Preparing answer", initial/idle → "Thinking". Stopped shows `Stopped`.
- **Activity feed** (below the answer, plain rows with a subtle vertical guide): green completed dots, red current dot, elapsed run time, visited-page count, and per-tool rows from `FeedItem`s. A `Stuck` event renders the "tap to help" card.
- **Assist:** tapping the stuck card calls `ChatViewModel.onAssistTapped()` and opens the assist screen (§8).
- **Composer** ("02 — Borderless"): one top divider; always-visible multiline input; icon-only paperclip → system photo picker → removable filename chips (per the reference); compact model picker showing the active model name; send/stop control — send is strawberry-red, stop shows only a small filled rounded square and freezes state immediately.
- **Attachments:** picked images go through `ImageStore`; chips remove without touching storage. On send with attachments to a model where `!visionSupported(model)`, show a heads-up before sending. `ChatMessage` gains `images`; `GoApiClient` encodes an OpenAI-style parts array (`text` + `image_url` data URI) when images are present.
- **Message menu** (long-press a user message, per `settings-menu-preview.png`): Edit (fills the composer), Copy (clipboard), Share (system share sheet), Delete — visually separated, strawberry red, opens a confirmation, deletes exactly that message row on confirm. An accessible actions button on each user message opens the same menu for keyboard users.

## 7. Multi-turn context

`AgentLoop.run` gains a history parameter; `ChatViewModel.send` passes the chat's stored turns (user prompts + assistant answers — tool traffic is never stored) ahead of the current prompt, images riding the current user turn. Follow-ups in one chat build on the full conversation. A prompt that needs no browsing simply gets answered; tools are available every turn, not a mode.

`ChatViewModel` also gains `open(chatId)`: loads a stored transcript into the UI state for home-card navigation, without starting a run.

`ChatStore` schema v2: `messages` gains `attachment_path`/`attachment_mime` (nullable); version bump 1→2 with `ALTER TABLE` migration; `saveMessage` extended; new `summaries()` and `clearAll()` (settings). The existing `messages()` query keeps its shape.

## 8. Assist screen

Per `assist-preview.png`: `Help needed` title, `Agent paused` status, dark custom browser chrome hosting the engine's real shared WebView via `AndroidView { engine.webView() }` — the real third-party page, never a mock. Back returns to the waiting chat (request stays pending; the stuck card remains). The coordinator auto-detects a clean load and the run resumes (feed shows `Resumed`). `Continue` is the manual fallback when completion isn't detected. `Cancel run` → `ChatViewModel.stop()` — aborts the run per FR14, including while waiting for assist. No auto-solving of anything, ever.

## 9. Settings screen

Per `settings-menu-preview.png`: back → home, `Settings` title; grouped rows — **Agent:** masked API-key editor over `SecurePrefs` (accessible show/hide), default model picker from the catalog; **Appearance:** `Berry & Cream`, dark (fixed display); **Storage & privacy:** stored chat count, strawberry `Clear chat history` with confirmation → `ChatStore.clearAll()`; **About:** version, OpenMono OFL license note. Display-name editor on the profile row (plain SharedPreferences). Editing is real but secrets never render in plaintext by default.

## 10. Files

Create: `ui/theme/Theme.kt`, `ui/theme/Type.kt` (+ `res/font/OpenMono-*.ttf`), `ui/HomeScreen.kt`, `ui/ChatScreen.kt`, `ui/AssistScreen.kt`, `ui/SettingsScreen.kt`, `ui/ChatsViewModel.kt`, `ui/SettingsViewModel.kt`, `ui/MarkdownText.kt`* , `ui/Format.kt`*, `ui/ImageStore.kt`*, `net/ModelCatalog.kt`*, `AssistSessionImpl.kt` (*moved, adapted package).
Modify: `MainActivity.kt` (graph + navigation), `ui/ChatViewModel.kt` (history, images, `open`), `agent/AgentLoop.kt` (history param), `net/ChatModels.kt` (`ChatMessage.images`), `net/GoApiClient.kt` (parts encoding), `store/ChatStore.kt` (schema v2, `summaries()`, `clearAll()`), `AndroidManifest.xml` (nothing new expected — no extra permissions; photo picker needs none).

## 11. Testing

House pattern (JUnit + Robolectric + MockWebServer): store tests (migration, `summaries()`, `clearAll()`), catalog tests (names/ordering/`visionSupported`), `ChatViewModel` tests (history threading, images, `open`), `AgentLoop` history test (prior turns reach the request; images ride the first user message — asserted against MockWebServer), and Robolectric Compose smoke tests per screen (render with representative state; menu confirm; composer chips).

## 12. Non-goals

Arbitrary file attachments (PDFs/documents) — images only, matching the proven pipeline; a later FR if wanted. Light theme, dynamic color, multi-window/tablet layouts. Cross-run cookie/logins and other Dec-03 non-goals stand. The HTML prototype branch stays parked and is not extended.
