# Strawberry UI Prototype Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build four polished, offline-capable HTML screens demonstrating Strawberry's home, agent chat, human verification, and settings flows.

**Architecture:** Static HTML/CSS pages share local design tokens and fonts. A small UMD JavaScript module owns deterministic chat state; DOM code in `chat.html` owns rendering and one interval. Local `marked` and `DOMPurify` handle untrusted Markdown safely.

**Tech Stack:** HTML5, CSS3, vanilla JavaScript, OpenMono WOFF2, marked, DOMPurify, Node.js built-in test runner.

**Spec:** `docs/superpowers/specs/2026-12-04-strawberry-home-screen-design.md`

## Approved Visual References

These images are normative visual references. Where a caption identifies a superseded region, implement the linked final reference instead of the older region.

### Home and palette

Use **01 — Berry & Cream**; other palette columns are rejected alternatives.

![Approved Berry & Cream home palette](../../../palette-preview.png)

### Chat hierarchy and activity

Use this reference for header, compact top status, full-width Markdown, detailed activity feed, and square stop icon. Its older boxed composer is superseded by the next reference.

![Approved chat hierarchy and activity](../../../chat-preview-refined.png)

### Final borderless composer

Use **02 — Borderless** on the right. It has one top divider and no divider between text and controls. The compact left option is rejected.

![Approved borderless composer with multiline text](../../../composer-text-options.png)

### Human verification

![Approved human verification screen](../../../assist-preview.png)

### Settings and long-press message menu

![Approved settings and message actions](../../../settings-menu-preview.png)

## Global Constraints

- Follow the approved images above as the required visual design, not optional inspiration. Match their layout, spacing, typography, colors, rounded corners, component hierarchy, and empty space; do not substitute a new design. Implement the caption-specified final regions where an older preview is superseded.
- Screens: `index.html`, `chat.html`, `assist.html`, `settings.html`.
- No framework, package manager, build step, backend, persistence, real uploads, or network requirement.
- Use Berry & Cream tokens exactly: background `#121311`, surface `#1C1E1A`, raised `#252821`, text `#F4EBDD`, muted `#B7B0A4`, strawberry `#E56773`, leaf `#9DB89B`, border `#34372F`, button text `#211416`.
- Use local OpenMono Regular, Medium, and SemiBold WOFF2 files plus OFL license; no external font requests.
- Agent answers are sanitized full-width Markdown, never bubbles.
- Thinking stages repeat until stopped; never fabricate agent completion.
- Human verification is a simulation; no automated CAPTCHA bypass.
- Controls require accessible names, keyboard operation, visible focus, and reduced-motion behavior.
- Work in the existing Strawberry git repository; do not initialize another repository.

## Review Focus

- Malicious Markdown: raw HTML, scripts, and `javascript:` links must not survive rendering; Task 3 includes browser assertions.
- Repeated lifecycle actions: rapid Start/Stop/reset and navigation must leave no active scheduler; Tasks 2 and 3 include fake-tick and DOM checks.
- Long-press near viewport edges: menu must remain usable and Escape/outside click must dismiss it; Task 4 includes positioning and keyboard checks.
- Destructive actions: message deletion and history clearing require explicit confirmation; Tasks 4 and 6 include cancel/confirm checks.
- Offline/local assets: every script, font, link, and navigation target must work over `file://`; Task 7 includes an external-URL and missing-file scan.

---

### Task 1: Foundation and Home Screen

**Files:**
- Create: `index.html`
- Create: `assets/fonts/OpenMono-Regular.woff2`
- Create: `assets/fonts/OpenMono-Medium.woff2`
- Create: `assets/fonts/OpenMono-SemiBold.woff2`
- Create: `assets/fonts/OFL.txt`
- Test: `tests/screens.test.cjs`

**Interfaces:**
- Produces: shared CSS custom properties `--bg`, `--surface`, `--raised`, `--text`, `--muted`, `--strawberry`, `--leaf`, `--border`, `--button-text` for copying into the other standalone pages.
- Produces: navigation targets `chat.html` and `settings.html`.

- [ ] **Step 1: Write failing home-screen tests**

Use `node:test`, `assert/strict`, and `fs` to assert `index.html` exists and contains the exact palette tokens, three local `@font-face` declarations, `+ New chat`, `Recent chats`, `Account & settings`, three chat cards, and links to `chat.html`/`settings.html`. Assert no external stylesheet/font URL and no `<script>` dependency.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/screens.test.cjs`  
Expected: FAIL because `index.html` does not exist.

- [ ] **Step 3: Extract only required font assets**

Extract the three named WOFF2 files and `OFL.txt` from `OpenMonoAll.zip` into `assets/fonts/`; preserve the original ZIP.

- [ ] **Step 4: Implement the home screen**

Build semantic header, scrollable recent-chat cards, and full-width account/settings bar using inline CSS. Add safe-area insets, mobile viewport behavior, desktop phone frame, focus styles, one-line preview truncation, and reduced-motion defaults. Link new chat/cards to `chat.html` and account bar to `settings.html`.

- [ ] **Step 5: Verify home tests**

Run: `node --test tests/screens.test.cjs`  
Expected: PASS for home-screen tests.

- [ ] **Step 6: Commit**

```bash
git add index.html assets/fonts tests/screens.test.cjs
git commit -m "feat: add Strawberry home screen foundation"
```

### Task 2: Deterministic Agent Demo State

**Files:**
- Create: `assets/js/agent-demo.js`
- Test: `tests/agent-demo.test.cjs`

**Interfaces:**
- Produces: global/CommonJS `StrawberryDemo.STAGES`, an array of `Thinking`, `Searching the web`, `Opening pages`, `Reading sources`, `Comparing findings`, `Preparing answer`.
- Produces: `StrawberryDemo.createAgentDemo()` returning `{ getState, start, stop, reset, waitForAssist, resume, tick }`.
- `getState()` returns `{ status, prompt, stageIndex, cycle, elapsedSeconds, visitedPages }`; status is `idle`, `running`, `waiting-for-assist`, or `stopped`.
- `start(prompt, elapsedSeconds = 0)` begins at the supplied elapsed time; `tick()` advances exactly one second; `stop()`/`reset()` make ticks inert; `waitForAssist()` pauses ticks; `resume()` continues from the same elapsed time.

- [ ] **Step 1: Write failing state tests**

Test initial idle state, prompt capture, six-stage order, stage transition every three seconds, wrap after stage 5 with incremented `cycle`, visited pages capped at 8, indefinite running after 100 ticks, stopped/reset/waiting ticks remaining unchanged, resume preserving elapsed time, and restart replacing prior state.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/agent-demo.test.cjs`  
Expected: FAIL because `StrawberryDemo` is unavailable.

- [ ] **Step 3: Implement the pure UMD state module**

Use closure state only; do not create intervals or touch DOM. Derive `stageIndex = Math.floor(elapsedSeconds / 3) % 6` and `cycle = Math.floor(elapsedSeconds / 18)` while running. Keep all status transitions guarded so waiting/stopped/idle ticks cannot advance state.

- [ ] **Step 4: Verify state tests**

Run: `node --test tests/agent-demo.test.cjs`  
Expected: PASS, including state still running after 100 ticks.

- [ ] **Step 5: Commit**

```bash
git add assets/js/agent-demo.js tests/agent-demo.test.cjs
git commit -m "feat: add deterministic agent activity state"
```

### Task 3: Chat Screen, Markdown, and Run Controls

**Files:**
- Create: `chat.html`
- Create: `assets/vendor/marked.min.js`
- Create: `assets/vendor/purify.min.js`
- Modify: `tests/screens.test.cjs`

**Interfaces:**
- Consumes: `StrawberryDemo.createAgentDemo()` and state shape from Task 2.
- Produces: chat query states `?run=active`, `?run=stopped`, and `?run=resume&elapsed=42`; navigation used by home and assist. `elapsed` restores the demo clock without storage.
- Produces: composer model picker and attachment input with removable filename chips.

- [ ] **Step 1: Add failing chat structure tests**

Assert local script order: vendor files, then `agent-demo.js`, then inline DOM wiring. Require back/home link, new-chat control, full-width answer region, compact status, plain activity feed, borderless composer, model picker, file input, and run button. Forbid an external script URL and an agent-answer bubble class.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/screens.test.cjs`  
Expected: FAIL for missing chat requirements.

- [ ] **Step 3: Vendor browser scripts locally**

Download minified browser builds of marked and DOMPurify with their license headers into `assets/vendor/`; do not load them from a CDN at runtime.

- [ ] **Step 4: Implement chat layout and Markdown rendering**

Match the approved refined preview: simple header, compact unboxed status/segments, full-width Markdown answer, plain detailed feed, and one-divider borderless composer. Configure marked without raw HTML; sanitize generated HTML through DOMPurify, forbid dangerous URLs, and add `rel="noopener noreferrer"` to external links.

- [ ] **Step 5: Wire exactly one scheduler and composer controls**

Use one `setInterval(() => demo.tick(), 1000)` while running and clear it on stop/reset/page hide. Render each snapshot without recreating the interval. Send starts/restarts the run; square-icon stop ends it; new chat resets; model selection updates its visible label; attachment changes create removable chips without reading/uploading files.

- [ ] **Step 6: Verify chat structure and state tests**

Run: `node --test tests/*.test.cjs`  
Expected: PASS.

- [ ] **Step 7: Browser-check Markdown security and scheduler cleanup**

Open `chat.html` via `file://`. Assert Markdown `<img src=x onerror=alert(1)>`, `<script>`, and `[click](javascript:alert(1))` produce no executable HTML or dangerous link. Start/stop/reset repeatedly and confirm only one timer updates elapsed time and stopped time never changes.

- [ ] **Step 8: Commit**

```bash
git add chat.html assets/vendor tests/screens.test.cjs
git commit -m "feat: add interactive Markdown chat screen"
```

### Task 4: User Message Context Menu

**Files:**
- Create: `assets/js/message-actions.js`
- Modify: `chat.html`
- Test: `tests/message-actions.test.cjs`

**Interfaces:**
- Produces: global/CommonJS `StrawberryMessageActions.positionMessageMenu(messageRect, menuSize, viewportSize)` returning clamped `{ top, left }` coordinates.
- Produces: menu actions `edit`, `copy`, `share`, `delete`.

- [ ] **Step 1: Write failing menu-position and structure tests**

Test normal anchoring plus right/bottom clamping at narrow viewport sizes. Assert menu has Edit, Copy, Share, separated Delete, Escape dismissal, outside-click dismissal, and delete confirmation. Require an accessible message-actions button as keyboard alternative to long press.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/message-actions.test.cjs`  
Expected: FAIL because menu behavior is unavailable.

- [ ] **Step 3: Implement long-press and anchored menu**

Implement the pure UMD positioning helper in `assets/js/message-actions.js` and load it before chat DOM wiring. Use pointer timing for touch hold, cancel on movement, and prevent only the relevant context menu. Dim conversation, outline selected message, clamp menu to viewport, close on outside/Escape, and restore focus to the triggering message action.

- [ ] **Step 4: Implement actions safely**

Edit copies prompt into composer and focuses it; Copy uses Clipboard API with fallback; Share uses Web Share with copy fallback; Delete opens confirmation and only removes after explicit confirm. Do not delete following messages implicitly.

- [ ] **Step 5: Verify action tests**

Run: `node --test tests/message-actions.test.cjs tests/agent-demo.test.cjs`  
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add chat.html assets/js/message-actions.js tests/message-actions.test.cjs
git commit -m "feat: add user message action menu"
```

### Task 5: Human Verification Screen

**Files:**
- Create: `assist.html`
- Modify: `chat.html`
- Modify: `tests/screens.test.cjs`

**Interfaces:**
- Consumes: chat waiting state and `?run=resume`/`?run=stopped` navigation.
- Produces: verification completion, Continue fallback, and Cancel run actions.

- [ ] **Step 1: Add failing assist-screen tests**

Assert `Help needed`, `Agent paused`, browser/site area, verification checkbox, Continue fallback, Cancel run, and links back to `chat.html`. Require explicit copy that verification occurs on the real website; prohibit auto-solving language/code.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/screens.test.cjs`  
Expected: FAIL for missing `assist.html`.

- [ ] **Step 3: Implement assist layout and demo transitions**

Match approved preview with dark custom browser chrome and light third-party content. Receive elapsed time as `assist.html?elapsed=42`. Checkbox completion and Continue return to `chat.html?run=resume&elapsed=42`; Cancel returns to `chat.html?run=stopped`; Back returns to the waiting chat with the same elapsed value.

- [ ] **Step 4: Add chat entry and verify flow**

Add an accessible demo human-assist action in chat. Test assist → resume, assist → cancel, and back navigation; ensure resume continues prior elapsed time rather than starting a new run.

- [ ] **Step 5: Run tests and commit**

Run: `node --test tests/*.test.cjs`  
Expected: PASS.

```bash
git add assist.html chat.html tests/screens.test.cjs
git commit -m "feat: add human verification flow"
```

### Task 6: Settings Screen

**Files:**
- Create: `settings.html`
- Modify: `tests/screens.test.cjs`

**Interfaces:**
- Produces: back link to `index.html`, local profile editor, masked API-key editor, default model selector, appearance display, and confirmed clear-history demo.

- [ ] **Step 1: Add failing settings tests**

Assert sections Agent, Appearance, Storage & privacy, About; masked API key; local-profile copy; default model; Berry & Cream dark theme; license link; and explicit clear-history confirmation. Assert no secret is written to localStorage, cookies, or query parameters.

- [ ] **Step 2: Run tests and confirm failure**

Run: `node --test tests/screens.test.cjs`  
Expected: FAIL for missing `settings.html`.

- [ ] **Step 3: Implement settings layout and nonpersistent controls**

Match approved grouped-row preview. Use password input with accessible show/hide for API key, native model select, profile dialog, and clear-history confirmation. Changes are visual demo state only; cancel leaves content unchanged and no secret persists.

- [ ] **Step 4: Verify settings tests**

Run: `node --test tests/screens.test.cjs`  
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add settings.html tests/screens.test.cjs
git commit -m "feat: add local-first settings screen"
```

### Task 7: Whole-Prototype Verification

**Files:**
- Modify only files needed to fix discovered defects.
- Create: `tests/offline.test.cjs`

**Interfaces:**
- Consumes: all screens and assets from Tasks 1–6.

- [ ] **Step 1: Write offline/link verification**

Parse local `src`/`href` attributes, ignore fragment links, assert every local target exists, and fail on external runtime asset URLs. Assert all pages declare viewport, language, title, local fonts, and accessible icon-button names.

- [ ] **Step 2: Run complete automated suite**

Run: `node --test tests/*.test.cjs`  
Expected: PASS with zero failed tests.

- [ ] **Step 3: Perform responsive and accessibility smoke checks**

At 320px, 390px, and desktop widths, inspect every screen for overflow. Verify keyboard navigation, focus restoration, long URLs/code blocks, reduced motion, readable contrast, message-menu clamping, and composer expansion with multiline text/file chips.

- [ ] **Step 4: Verify complete offline user flows**

With network disabled, open `index.html` and traverse home → chat → assist → resumed/stopped chat → home → settings. Confirm no console errors, missing assets, fabricated run completion, or real data persistence.

- [ ] **Step 5: Commit verified fixes**

```bash
git add index.html chat.html assist.html settings.html assets tests docs palette-preview.png chat-preview-refined.png composer-text-options.png assist-preview.png settings-menu-preview.png
git commit -m "test: verify Strawberry prototype flows"
```
