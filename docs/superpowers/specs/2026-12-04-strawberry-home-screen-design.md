# Strawberry UI Prototype — Design Spec

**Date:** 2026-12-04  
**Status:** Approved in conversation  
**Project home:** `~/projects/strawberry`

## 1. Purpose

Create an interactive HTML prototype of Strawberry, a phone-only AI browsing agent. The prototype covers home, chat, human verification, settings, and user-message actions. The Android app and agent implementation live in this same repository; this task is a front-end design prototype without backend integration.

## 2. Scope

### Included

- `index.html`: home screen with new chat and previous chats.
- `chat.html`: Markdown conversation, indefinite agent-stage simulation, composer, attachments, and long-press message actions.
- `assist.html`: full-screen human CAPTCHA/Cloudflare verification simulation.
- `settings.html`: local profile, agent settings, appearance, storage/privacy, and app information.
- Local OpenMono fonts extracted from `OpenMonoAll.zip`, with their OFL license.
- Mobile full-screen layouts and centered phone-sized previews on desktop.
- Vanilla-JS demo navigation and state transitions.
- Sanitized Markdown rendering using local vendor scripts.
- Semantic controls, keyboard support, visible focus states, accessible names, and reduced-motion support.

### Excluded

- Real agent execution, accounts, persistence, API calls, uploads, and backend integration.
- Real CAPTCHA solving or automated bypass. Verification is always completed by the user on the real site in the Android app.
- Automatic fake completion of an agent run.
- Dock, gradients, decorative center artwork, suggestions, and agent-answer bubbles.

## 3. Shared Visual Design

### Palette: Berry & Cream

| Token | Hex | Use |
|---|---|---|
| Background | `#121311` | Main screens |
| Surface | `#1C1E1A` | Cards, grouped settings, selected messages |
| Raised | `#252821` | Avatar, hover, model picker, active surfaces |
| Text | `#F4EBDD` | Headings and primary content |
| Muted text | `#B7B0A4` | Secondary labels and metadata |
| Strawberry | `#E56773` | Primary actions, current stage, destructive accents |
| Leaf | `#9DB89B` | Completed stages and source indicators |
| Border | `#34372F` | Subtle outlines and dividers |
| Button text | `#211416` | Text/icons on strawberry-red buttons |

Red marks primary actions and current state; green remains a minor accent. No decorative gradients.

### Typography

Use OpenMono throughout:

- Regular: body copy, metadata, Markdown content, and settings details.
- Medium: chat titles and Markdown emphasis.
- SemiBold: wordmark, headings, and buttons.

Extract only `OpenMono-Regular.woff2`, `OpenMono-Medium.woff2`, and `OpenMono-SemiBold.woff2`. Define them with `@font-face`; use monospace as fallback.

### Shared layout

- One-pixel borders and dividers rather than heavy shadows.
- Consistent rounded corners and spacing.
- Safe-area-aware phone layouts; independent content scrolling where needed.
- Centered phone-sized frame on larger screens.
- No overflow from long prompts, URLs, code blocks, filenames, or settings values.

## 4. Home Screen — `index.html`

1. **Header**
   - Lowercase `strawberry` wordmark.
   - Rounded strawberry-red `+ New chat` button linking to idle `chat.html`.
2. **Recent chats**
   - Muted uppercase label and scrollable stack of rounded cards.
   - Each card has a title, one-line truncated preview, relative timestamp, source count, green status dot, and chevron.
   - Cards link to `chat.html` with a sample active run.
3. **Account/settings bar**
   - Original full-width rounded bar below the chat list.
   - Circular avatar, account name, `Account & settings` subtitle, and settings icon.
   - Links to `settings.html`.

## 5. Chat Screen — `chat.html`

### Structure

1. **Top bar**
   - Back button returning to `index.html`.
   - Simple `Chat` title.
   - New-chat button resetting to idle state.
   - No model picker in the header.
2. **Conversation**
   - User prompts appear as compact, right-aligned messages.
   - Agent output is a full-width Markdown document with no bubble or enclosing card.
   - Markdown supports headings, paragraphs, lists, links, emphasis, inline code, code blocks, and blockquotes.
   - Source links are secondary and open safely in a new tab.
3. **Compact current status**
   - Appears at the start of the agent response before the Markdown answer.
   - Unboxed and small: current-stage label, pulsing dot, and six short stage segments only.
   - No enclosing card, breadcrumbs, elapsed time, or counts.
4. **Plain activity feed**
   - Appears below the agent answer.
   - Unboxed recent-action list with subtle vertical guide, green completed dots, red current dot, elapsed time, result counts, and source progress.
   - Stages: `Thinking → Searching the web → Opening pages → Reading sources → Comparing findings → Preparing answer`.
   - After the final stage, the sequence repeats indefinitely until stopped. It never declares success on its own.
5. **Human-assist entry**
   - Demo action opens `assist.html` in a waiting-for-assist state.
6. **Borderless composer**
   - One subtle top divider and no outer composer card.
   - Always-visible multiline prompt input; no divider between input and action row.
   - Icon-only attachment button, adjacent native model picker, and strawberry-red run-control button.
   - Idle control shows Send; running control shows only a small filled rounded square and stops the run.
   - Local file picker displays selected names as removable chips; files are not uploaded.
   - Send adds the prompt, clears the composer, and starts the activity loop.
   - Stop freezes timers and animation state immediately and displays `Stopped`.

### Long-press message actions

- Holding a user message dims the conversation, outlines the selected message, and opens an anchored context menu.
- Actions: **Edit, Copy, Share, Delete**.
- Edit places the prompt back in the composer.
- Copy uses the Clipboard API with a local fallback.
- Share uses Web Share when available and otherwise copies the text.
- Delete is visually separated, uses strawberry red, and requires confirmation.
- Tapping outside or pressing Escape dismisses the menu. Keyboard users can open the same menu through an accessible message-actions button.

### State and data flow

Use explicit demo states: `idle`, `running`, `waiting-for-assist`, and `stopped`. A single scheduler advances stages and counters. Starting cancels any previous scheduler; stopping and resetting cancel it too. No run reaches a fake completed state.

Treat Markdown responses as untrusted. Parse with locally vendored `marked`, sanitize with locally vendored `DOMPurify`, disable raw HTML, and never inject unsanitized agent text.

## 6. Human Verification — `assist.html`

- Full-screen layout titled `Help needed` with back navigation to the paused chat.
- Short explanation: the real site needs a human check and Strawberry is waiting.
- Large simulated browser area with custom dark browser chrome and light third-party page content.
- Simulated verification checkbox is only a prototype visual. The real Android app uses a visible Android `WebView`; CAPTCHA/Cloudflare content comes from the real website and is never recreated or auto-solved by Strawberry.
- `Agent paused` status remains visible.
- Completion returns to `chat.html` and resumes the loop. `Continue` is a manual fallback when completion is not detected.
- `Cancel run` returns to chat in stopped state.

## 7. Settings — `settings.html`

1. **Header:** back button and `Settings` title.
2. **Local profile:** avatar, display name, `Local profile · on this device`.
3. **Agent:** OpenCode Go API key masked in the display and default model selection.
4. **Appearance:** `Berry & Cream`, dark theme.
5. **Storage & privacy:** local conversation count/history and red `Clear chat history` action with confirmation.
6. **About:** app version and open-source licenses.

Prototype controls demonstrate editing and confirmation but do not persist secrets or erase real data. No notifications, billing, or online-account settings.

## 8. Files

- `index.html`, `chat.html`, `assist.html`, `settings.html` — four prototype screens.
- `assets/fonts/OpenMono-*.woff2` and `assets/fonts/OFL.txt` — local fonts and license.
- `assets/vendor/marked.min.js` and `assets/vendor/purify.min.js` — local Markdown parser and sanitizer.
- Exploratory SVG/PNG/HTML previews — design artifacts, not app dependencies.

No package manager, framework, build step, or network connection is required to view the finished prototype.

## 9. Verification

- Open all pages directly without a build step or network access.
- Confirm fonts and vendor scripts load locally.
- Test navigation among all four screens and all demo controls.
- Let the activity loop run through multiple cycles; verify no fabricated completion and no scheduler survives Stop/reset.
- Test attachments, removable chips, model selection, and message actions by pointer and keyboard.
- Test assist completion, Continue fallback, and Cancel run.
- Test settings edit/confirmation dialogs without persisting secrets or deleting real data.
- Verify Markdown structure and safe links, and confirm raw HTML/scripts are removed.
- Check narrow mobile and desktop layouts, keyboard focus, accessible names, reduced motion, and contrast.
