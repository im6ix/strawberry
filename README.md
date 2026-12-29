# Strawberry

**A phone-only Android AI agent that searches, browses, remembers, and gets things done on-device.**

Strawberry is a native Android app built with Kotlin and Jetpack Compose. Give it a goal and it
searches the web, opens real pages in an on-device browser, remembers what matters, and answers with
sources. Create specialist agents, put them in group chats, or let them keep working in the
background on a schedule — with no server, VPS, or external search API.

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/home.png" width="250" alt="Strawberry home screen"><br><sub>Home</sub></td>
    <td align="center"><img src="docs/screenshots/chat.png" width="250" alt="Strawberry chat with sourced answer"><br><sub>Chat with sources</sub></td>
    <td align="center"><img src="docs/screenshots/group-chat.png" width="250" alt="Strawberry group chat with multiple agents"><br><sub>Group chat</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/memory.png" width="250" alt="Strawberry memory screen"><br><sub>Shared and private memory</sub></td>
    <td align="center"><img src="docs/screenshots/settings.png" width="250" alt="Strawberry settings screen"><br><sub>Local-first settings</sub></td>
    <td></td>
  </tr>
</table>

<sub>Real app screens with sample conversations.</sub>

## Features

### On-device web browsing

Strawberry searches and reads the web on the phone itself. It starts with a fast HTTP fetch and
extracts clean, readable page text with links and citations. When a page needs JavaScript, fails
the fast path, or returns a bot challenge, it falls back to a shared Chromium WebView with cookies
preserved for the run.

You can watch the agent work or take over in the in-app browser. It can search with DuckDuckGo
without an API key, open pages, find text on a page, and scroll or click through the current
browser page. Every answer can cite the pages it read.

### Human assist when a site blocks the agent

CAPTCHAs, Cloudflare checks, and other verification walls never leave a run stuck. The agent
pauses, shows a **Help needed** screen with the real site in the in-app browser, and waits while
you complete the check. Once the page loads cleanly, the run resumes automatically. You can also
continue manually or cancel the run.

### A team of agents, not just one chatbot

Strawberry is the built-in supervisor and default assistant. Describe a new specialist in plain
language and Strawberry derives its name, avatar, description, private instructions, and its own
thread. Agents have persistent identities and can be edited later.

In a group chat, agents are selected explicitly with `@name` or chosen automatically by a lightweight
router. Agents can delegate tasks to each other in the same thread, with loop detection and depth
limits. The turn chain shows who spoke, keeps everyone's context coherent, and pauses as one unit
when an approval is needed.

### Memory that compounds

Agents share a common memory of preferences and facts about you, and each agent has its own
private job knowledge. They can save memories explicitly, learn from conversations passively, and
Strawberry periodically consolidates notes into durable memory.

Older thread history is compacted into rolling summaries while the raw transcript stays stored
locally. Deterministic recall tools let agents search their own past threads, list related
conversations, and open the right one when you refer back to something from another chat.

### Background work on your phone

Agents can create their own schedules through chat as they work. Schedules can be one-time or cron
recurring, with timezone and DST handling, and are executed in the background through WorkManager.

Each schedule has a mode:

- **Report** — deliver a result every run, such as a digest or reminder.
- **Monitor** — keep a verified baseline observation, stay quiet when nothing meaningful changed,
  and message you only for a real change.

Results are written back into the chat that created the schedule. Important updates also raise an
Android notification that opens that conversation directly. Calendar tools let agents read and
write Android calendar events with permission gating.

### Approvals and guardrails

Sensitive actions and agent questions become first-class approval cards instead of silent tool
calls. A run parks at a checkpoint with its full state, survives app restarts and background work,
and resumes exactly where it paused once you answer. Policy gates and per-agent grants control
which capabilities each agent can use without a prompt every time.

### Private by design

Chat history, memories, agents, and schedules live in app-private storage on the device. The
OpenCode Go API key is encrypted with AES-GCM through Android Keystore, and secrets never appear in
plaintext in the UI. Cloud backup and device transfer are disabled. There is no telemetry or
account server — the only traffic leaving the phone is the model request and the pages you ask
Strawberry to read.

### Built for the phone

Strawberry uses a fixed dark **Berry & Cream** Material 3 theme with OpenMono typography. Answers
stream as full-width Markdown documents with source links, tool activity appears in a compact live
feed, and images can be attached to prompts when the chosen model supports vision. Long-press a
sent message to edit, copy, share, or delete it.

## Documentation

- [Initial design](docs/superpowers/specs/2026-12-03-strawberry-design.md)
- [Multi-agent design](docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md)
- [Scheduled agent checks](docs/superpowers/specs/2026-12-23-strawberry-scheduled-agent-checks-design.md)
- [Browser automation and vault design](docs/superpowers/specs/2026-12-29-strawberry-browser-vault-and-fixes-design.md)
- [Agent notes and progress tracker](AGENTS.md)

## Credits

- OpenMono typeface, licensed under the SIL Open Font License
  ([license text](docs/OFL-OpenMono.txt))
