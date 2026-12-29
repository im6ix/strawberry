# Agent notes

Read this first when starting a new session on Strawberry.

## How we work

This project is built step by step, one small piece at a time. Add the smallest
working piece first, verify it, then fix and add what is missing.

1. **Ask exactly one question per message.** Wait for the answer before asking
   the next question. Never batch questions.
2. Use the answers to narrow the design. Do not write code until the decisions
   are settled.
3. When the design is settled, implement the smallest piece yourself, then
   explain what changed and why. Do not dump a whole feature at once.
4. In this project the agent writes the code. After each small piece, explain
   each changed block clearly, including what it does and any library call or
   syntax that is new or non-obvious. Keep the progress list in this file
   updated as pieces are completed.
5. Prefer the smallest working design. Question unnecessary complexity.
6. Tests come after the behavior is visible unless the owner asks for test-first.
7. The owner may have files open in Neovim. If the agent changes a file on disk,
   tell the owner to `:e!` before editing; otherwise saving the stale buffer
   overwrites the change.

## Project snapshot

- Repo: `/home/six/projects/strawberry` (Android app, package `ai.strawberry`).
- Kotlin and Jetpack Compose. `minSdk = 24`, `compileSdk = 36`,
  `targetSdk = 36`, Java 17.
- Commands:
  - Unit tests: `./gradlew testDebugUnitTest --console=plain`
  - Build debug APK: `./gradlew assembleDebug`
- Unit tests use JUnit 4, Robolectric, and Compose UI testing. They live under
  `app/src/test/java/ai/strawberry`. Current baseline: **531 tests passing**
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
  notify/       ScheduleNotifier, AppPresence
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
- `ScheduleCreateTool` currently forces agent-owned schedules to the agent's
  main thread. `ScheduleNotifier` currently uses default-importance channels
  `scheduled_updates` and `approvals`.
- `SystemPrompt.kt` currently contains em dashes in teammate formatting and
  guidance text.
- Secret storage pattern to follow: `SecurePrefs` encrypts with AES/GCM using
  `KeyProvider` (`KeystoreKeyProvider` in production, `FakeKeyProvider` in
  tests). The vault must use its own dedicated key alias.
- Robolectric tests commonly use `@Config(sdk = [35])`; Compose UI tests need
  `testOptions.unitTests.isIncludeAndroidResources = true` (already set).

## Current work: browser automation, credential vault, and small fixes

Spec: `docs/superpowers/specs/2026-12-29-strawberry-browser-vault-and-fixes-design.md`

Status as of 2026-12-29: spec approved, implementation not started.

Progress (update this list as each small piece lands and is verified):

- [x] Design spec written and committed
- [x] Reminder thread targeting fix and test
- [ ] Heads-up notification channels fix and test
- [ ] System prompt em dash removal and test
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

- 2026-12-29: Reminder thread targeting fixed. `ScheduleCreateTool` now uses
  `ctx.info.threadId ?: ctx.info.chatId` instead of redirecting agent-owned
  schedules to the agent's main thread; removed the unused
  `ScheduleStore.mainThreadId` helper and `chatStore` constructor argument.
  Added tests for a secondary Strawberry thread, agent secondary thread, and
  report delivery/deep link targeting that thread. Full suite: 531 tests
  passing.

## Next

The next small slice is the heads-up notification channels fix. Then the
system prompt em dash removal, then the vault and browser pieces one at a time.
