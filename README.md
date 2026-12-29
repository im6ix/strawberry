# Strawberry

**A phone-only Android AI agent that searches, browses, remembers, and gets things done on-device.**

Strawberry is a native Android app built with Kotlin and Jetpack Compose. Give it a goal and it
searches the web, reads real pages in an on-device browser, remembers what matters, and answers with
sources. Create specialist agents, put them in group chats, or let them work in the background on a
schedule. No server, VPS, or external search API is required.

## Design previews

<table>
  <tr>
    <td align="center"><img src="chat-preview-refined.png" width="250" alt="Chat screen design preview"><br><sub>Chat with live activity</sub></td>
    <td align="center"><img src="assist-preview.png" width="250" alt="Human verification design preview"><br><sub>Human assist for CAPTCHAs</sub></td>
    <td align="center"><img src="settings-menu-preview.png" width="250" alt="Settings and message actions design preview"><br><sub>Settings and message actions</sub></td>
  </tr>
</table>

## Features

- **On-device web browsing** — Keyless DuckDuckGo search, a fast HTTP + Jsoup fetch tier, and a
  shared Chromium WebView fallback for JavaScript-heavy or protected pages.
- **Human assist** — When a site throws up a CAPTCHA or bot check, the run pauses and opens the
  real page so you can complete the check. Strawberry resumes automatically afterward.
- **Multiple agents and group chats** — A built-in supervisor, Strawberry, plus specialist agents
  you can create by describing their job. Agents can be mentioned, delegated to, and grouped.
- **Memory and recall** — Shared and per-agent memory, passive learning notes, thread summaries,
  and deterministic history search tools.
- **Background schedules** — Agents can create recurring cron or one-time schedules through chat.
  Scheduled runs use WorkManager and can report every run or stay quiet until a monitored page
  actually changes.
- **Calendar tools** — Read and write Android calendar events with permission gating.
- **Approvals** — Sensitive actions and agent questions pause the run and resume it once you
  answer.
- **Private by design** — Chat history, memories, and schedules stay in app-private storage. The
  OpenCode Go API key is encrypted with AES-GCM through Android Keystore. Cloud backup and device
  transfer are disabled; there is no telemetry.
- **Berry & Cream UI** — A fixed dark Material 3 theme with OpenMono typography, streaming
  answers, image attachments, Markdown rendering, and a visible browser for taking over.

## Requirements

- Android 7.0+ (API 24), built against Android SDK 36
- JDK 17
- An [OpenCode Go](https://opencode.ai) API key

## Build and run

```bash
# Build the debug APK
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it on a device or run it
from Android Studio.

On first launch, open **Settings → Agent** and paste your OpenCode Go API key, then choose a model.
The key is stored encrypted on the device.

## Tests

```bash
./gradlew testDebugUnitTest --console=plain
```

The unit suite uses JUnit 4, Robolectric, Compose UI testing, MockWebServer, and Rhino. Tests are
fully offline — they never hit the real network or a live model.

## Tech stack

- **Language and UI:** Kotlin, Jetpack Compose, Material 3
- **Networking and parsing:** OkHttp, Jsoup, Android WebView
- **Storage:** Android SQLite, SharedPreferences, Android Keystore (AES-GCM)
- **Background work:** WorkManager
- **Testing:** JUnit 4, Robolectric, Compose UI test, MockWebServer, Rhino

## Project layout

```text
app/src/main/java/ai/strawberry/
  agent/      Agent loop, turn chains, prompts, context assembly, tools, policy gates
  approval/   Paused approval requests, checkpoints, resume workers
  assist/     Human-assist coordinator for challenged browser pages
  browse/     Fast fetcher, shared WebView engine, extraction, challenge detection
  calendar/   Android CalendarContract gateway
  memory/     Memory sweeper and passive learning notes
  net/        OpenCode Go streaming client and model catalog
  schedule/   Cron scheduling, background runs, reports, monitors
  settings/   Encrypted prefs and Keystore key provider
  store/      Chat, agent, approval, and memory stores
  tools/      Web search, visit, find, interact, schedule, and calendar tools
  ui/         Compose screens, theme, Markdown, and view models
```

## Documentation

- [Initial design](docs/superpowers/specs/2026-12-03-strawberry-design.md)
- [Multi-agent design](docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md)
- [Scheduled agent checks](docs/superpowers/specs/2026-12-23-strawberry-scheduled-agent-checks-design.md)
- [Browser automation and vault design](docs/superpowers/specs/2026-12-29-strawberry-browser-vault-and-fixes-design.md)
- [Agent notes and progress tracker](AGENTS.md)

## Credits

- OpenMono typeface, licensed under the SIL Open Font License
  ([license text](docs/OFL-OpenMono.txt))
