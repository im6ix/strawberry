# Agent notes

Read this first when starting a new session on Strawberry.

## How we work

This project is built step by step, one small piece at a time. Add the smallest
working piece first, verify it, then fix and add what is missing.

1. **Ask exactly one question per message.** Wait for the answer before asking
   the next question. Never batch questions.
2. Use the answers to narrow the design. Do not write code until the decisions
   are settled.
3. When the design is settled, show **one small code block per message** with
   its explanation. Wait for the owner to say go ahead before editing any file.
   Do not show two blocks in one message and do not dump a whole feature.
4. After the owner approves a block, apply it, verify when useful, and update
   the progress list in this file. Then show the next single block. In this
   project the agent writes the code, but the owner approves each new behavior
   block before it lands. Explain the block clearly, including what it does and
   any library call or syntax that is new or non-obvious. Mechanical wiring
   updates that just pass a new argument, update call sites, or adjust test
   setup do not need a separate approval; apply them directly and mention them
   briefly without asking.
5. Prefer the smallest working design. Question unnecessary complexity.
6. Tests come after the behavior is visible unless the owner asks for test-first.

## Project snapshot

- Repo: `/home/six/projects/strawberry` (Android app, package `ai.strawberry`).
- Kotlin and Jetpack Compose. `minSdk = 24`, `compileSdk = 36`,
  `targetSdk = 36`, Java 17.
- Commands:
  - Unit tests: `./gradlew testDebugUnitTest --console=plain`
  - Build debug APK: `./gradlew assembleDebug`
- Unit tests use JUnit 4, Robolectric, and Compose UI testing. They live under
  `app/src/test/java/ai/strawberry`. Current baseline: **546 tests passing**
  (verified 2026-12-29).
- Test helpers and fakes: `ScriptedModel` for agent loops, `FakeEngine` for
  browser tools, `FakeKeyProvider` for `SecurePrefs`, `FakeScheduleScheduler`
  for schedules. Do not hit the real network or model in tests.
- Cloud backup and device transfer are disabled in
  `app/src/main/res/xml/data_extraction_rules.xml` and the manifest.

Architecture:

```text
app/src/main/java/ai/strawberry/
  MainActivity.kt, StrawberryApp.kt, AppContainer.kt  shared app graph and screens
  agent/        AgentLoop, TurnChainRunner, SystemPrompt, tools, approvals
  browse/       AndroidWebViewEngine (shared WebView), FetchEngine, FastFetcher,
                ChallengeDetector, ExtractionJs, PageTextExtractor, WebViewCookieJar
  tools/        VisitTool, InteractTool, FindOnPageTool, WebSearchTool,
                ScheduleTools, CalendarTools, ScheduleToolSupport
  store/        ChatStore, AgentStore, ApprovalStore, MemoryStore, models
  schedule/     ScheduleStore, ScheduleScheduler, ScheduledRunExecutor,
                ProductionBackgroundAgentFactory, CronSchedule, BackgroundPrompt
  approval/     ApprovalManager, approval workers
  notify/       ScheduleNotifier, AgentAvatarBitmap, AppPresence
  settings/     SecurePrefs (AES-GCM via KeyProvider), KeystoreKeyProvider
  ui/           Compose screens: chat, home, settings, assist, memory, agents
  calendar/     AndroidCalendarGateway
  memory/       MemorySweeper, LearningNoteExtractor, MemoryPrompt
  search/       DdgSearcher
```

Key facts:

- `AndroidWebViewEngine` owns one shared `WebView` for foreground and
  background browser work. `WebViewCookieJar` shares its cookies with OkHttp
  fast fetches. The engine has `load(url, visible)` and `interact(url, action,
  selector)`; `InteractTool` currently only supports scroll and click by CSS
  selector.
- `FetchEngine` tries `FastFetcher` first, then the WebView tier, and hands off
  to `AssistGateway` on a challenge. Foreground handoff uses `AssistCoordinator`
  and `AssistScreen`. Background `ProductionBackgroundAgentFactory` currently
  uses a no-op assist gateway.
- `AgentLoop` runs model/tool loops through `TurnChainRunner`. Tools are
  registered per run. Approvals park the loop via `ApprovalRequiredException`
  and resume through `ApprovalManager` checkpoints. Capability gates live in
  `PolicyGate.kt`.
- Schedules now target the current thread (`ctx.info.threadId ?: chatId`), not
  the owning agent's main thread. `ScheduleNotifier` requires `AgentStore`, uses
  high-importance `scheduled_updates_v2` and `approvals_v2` channels, and shows
  agent names and avatars in notifications.
- `SystemPrompt.kt` uses a distilled blunt lowercase texting voice with no
  markdown or em dashes. All agent messages go through the `send_message` tool,
  which stores and streams each bubble separately in direct, group, delegated,
  and background runs. Background runs deliver one notification when finished.
- Secret storage pattern to follow: `SecurePrefs` encrypts with AES/GCM using
  `KeyProvider` (`KeystoreKeyProvider` in production, `FakeKeyProvider` in
  tests). The vault must use its own dedicated key alias.
- Robolectric tests commonly use `@Config(sdk = [35])`; Compose UI tests need
  `testOptions.unitTests.isIncludeAndroidResources = true` (already set).

## Current work: browser automation, credential vault, and small fixes

Spec: `docs/superpowers/specs/2026-12-29-strawberry-browser-vault-and-fixes-design.md`

Status as of 2026-12-29: spec approved, implementation in progress.

Progress (update this list as each small piece lands and is verified):

- [x] Design spec written and committed
- [x] Reminder thread targeting fix and test
- [x] Heads-up notification channels fix and test (including agent name and avatar)
- [x] System prompt distilled voice, no em dashes or markdown, and tests
- [x] Multi-message assistant replies via `send_message` and tests
- [ ] Encrypted vault store and tests
- [ ] Vault Settings screen
- [ ] Playwright-style browser semantic snapshot and tests
- [ ] Browser actions (click, type, select, check/uncheck, press, scroll,
      back/forward/refresh) and tests
- [ ] Browser tool wiring and prompt guidance
- [ ] `list_logins` and `sign_in` with exact-host approval and tests
- [ ] Foreground and background 2FA/challenge handoff and tests
- [ ] Full verification pass

## Done log

- 2026-12-29: Multi-message assistant replies implemented via the always-available
  `send_message` tool. Each call stores one assistant bubble immediately and emits
  live transcript updates in direct and group chats; `send_message` tool feed rows
  are hidden. Plain final assistant text is ignored. Delegated messages are stored
  and returned as the delegate result. Scheduled background runs collect messages,
  save them at completion, and post one notification using the last message;
  monitor runs with no message stay quiet. Prompt and background prompt updated;
  circuit tests added and existing scripts migrated. Full suite: 546 tests
  passing.

- 2026-12-29: System prompt voice distilled from roleplay samples and em dashes
  removed. Prompt now forbids markdown formatting and em dashes, uses lowercase
  casual texting, blunt direct tone, one question at a time, progressive
  instructions, and plain failure/limit replies. Added tests asserting no em
  dash appears in any rendered prompt and the no-em-dash rule is present. Full
  suite: 536 tests passing.

- 2026-12-29: Heads-up notifications done. Scheduled and approval channels moved to versioned high-importance ids (`scheduled_updates_v2`, `approvals_v2`) with legacy channel cleanup and high priority for pre-Oreo. Notifications now resolve the sender agent via required `AgentStore`, show agent name and avatar on scheduled reminders, keep action titles on approvals, and render avatar bitmaps (photo center-crop or emoji/initial on color) with pixel tests. Full suite: 535 tests passing.

- 2026-12-29: Reminder thread targeting fixed. `ScheduleCreateTool` now uses
  `ctx.info.threadId ?: ctx.info.chatId` instead of redirecting agent-owned
  schedules to the agent's main thread; removed the unused
  `ScheduleStore.mainThreadId` helper and `chatStore` constructor argument.
  Added tests for a secondary Strawberry thread, agent secondary thread, and
  report delivery/deep link targeting that thread. Full suite: 531 tests
  passing.

## Next

The next small slice is the encrypted vault store and tests. Then the vault
Settings screen and browser pieces one at a time.
