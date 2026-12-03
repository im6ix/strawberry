# Strawberry — Design Spec

**Date:** 2026-12-03
**Status:** Approved in conversation; pending written review
**Project home:** `~/projects/strawberry`

## 1. Purpose

Strawberry is a phone-only Android AI browsing agent. The user types a goal
("look this up on every retail store and tell me the reviews"); a
tool-calling model runs an agent loop that **searches, opens, and reads real
web pages on the device itself** — no server, no VPS, no MCP, no search API
keys — then answers with citations.

The differentiating feature is **human assist**: when a page is stuck behind
Cloudflare/captcha, the agent never stays stuck — it pauses, shows a card,
the user taps once and solves the challenge in a visible WebView, and the run
resumes automatically.

Strawberry is a miniature of Mangosteen (same OpenCode Go backend, same
theme/streaming patterns), focused on agentic browsing instead of chat.

## 2. Requirements

### 2.1 Functional

| ID | Requirement |
|----|-------------|
| FR1 | User sends a prompt; agent streams the final answer with source links. |
| FR2 | Agent loop uses OpenAI-style tool calling against the OpenCode Go API; client-side execution; hard step cap of 20 tool calls per run. |
| FR3 | `web_search(query)` scrapes `https://lite.duckduckgo.com/lite/?q=` and returns ≤10 hits (title, url, snippet). Keyless. |
| FR4 | `visit(url)` opens the page via the two-tier browsing engine and returns title, extracted text (capped at 12,000 chars), and ≤30 outbound links, plus a `page_id` for later reference. |
| FR5 | `find_on_page(page_id, needle)` searches the cached extraction of a previously visited page and returns matching lines with context. |
| FR6 | Fast fetch tier: plain HTTP GET (OkHttp, 15s timeout) + HTML text extraction (Jsoup). Used first for every URL. |
| FR7 | WebView tier: offscreen Android WebView (real Chromium) used when the fast tier fails, looks JS-rendered, or returns a challenge page. |
| FR8 | Challenge detection on both tiers: Cloudflare/Turnstile markers, captcha markers, HTTP 403, and "empty JS shell" (near-zero text). |
| FR9 | Human assist: on a stuck page the activity feed shows a card ("tap to help"); one tap opens a visible WebView; completion is detected and the run resumes automatically. WebView cookies persist for the rest of the run. |
| FR10 | Live activity feed: streaming events for searching, visiting, stuck, resumed, failed, and per-tool results. |
| FR11 | Model picker restricted to tool-calling models (DeepSeek, GLM, Kimi, Qwen, and other function-calling OpenCode Go models). |
| FR12 | OpenCode Go API key stored AES/GCM-encrypted with an Android Keystore key (Mangosteen SecurePrefs pattern). |
| FR13 | Conversation history persists locally in SQLite. |
| FR14 | Stop button aborts the run cleanly, including while waiting for human assist. |

### 2.2 Non-functional

| ID | Requirement |
|----|-------------|
| NFR1 | Infrastructure: nothing but the phone + OpenCode Go API key. No owned servers, no third-party API keys, no telemetry. |
| NFR2 | Battery/memory: fast tier first; WebView only on fallback; one offscreen WebView at a time; per-visit budgets. |
| NFR3 | Per-visit budget: 20s timeout, 12,000-char extraction cap, ≤30 links returned; run budget: 20 tool calls. |
| NFR4 | Robustness: a single tool failure (bad URL, network error, timeout) returns an error result to the model — the run continues; the system prompt instructs the model to skip-and-move-on. |
| NFR5 | Privacy: all state on-device; the only data leaving the phone is the LLM request and the pages themselves. |
| NFR6 | Platform: Android 7.0+ (minSdk 24), Kotlin 2.x, Jetpack Compose Material 3, matching Mangosteen's stack. |
| NFR7 | Dependencies minimal: OkHttp, Jsoup, kotlinx-coroutines, Compose. No Playwright, no Node, no Rust. |
| NFR8 | DDG markup change tolerance: the search scraper is isolated behind one class; on parse failure it returns an error result, and the agent falls back to model-known URLs. |

### 2.3 Domain

**Entities**

- **AgentRun** — one prompt-to-answer execution; owns the message list and the step counter.
- **ToolCall** — a model-issued `{name, args}` request with a unique id.
- **ExtractedPage** — `{page_id, url, title, text, links}`; the distilled, model-readable form of a visited page. Cached per run.
- **SearchHit** — `{title, url, snippet}`; one seed result.
- **ChallengeEvent** — a browsing-tier verdict that a page is blocked by a bot wall.
- **AssistRequest** — a paused run + the URL awaiting the human; resolved by the user in a visible WebView.
- **ActivityEvent** — a feed item shown to the user (🔍/📄/⚠️/▶).

**Invariants**

- I1: A run never exceeds 20 tool calls; at cap the model is forced to answer.
- I2: Every visited page produces exactly one `page_id`; re-visiting a URL within a run returns the cached extraction (no double fetch).
- I3: While an AssistRequest is open, the run is suspended — no further tool calls execute until it resolves or the run is aborted.
- I4: Extraction output is always capped (12k chars / 30 links); no page can exceed the model context budget.
- I5: A tool never throws to the loop — failures become error ToolResults.

**Domain language:** *seed* (search result batch), *browsing tier* (fast fetch → WebView fallback), *fast path / slow path*, *human assist*.

## 3. Architecture

### 3.1 Component overview

```
┌────────────────────────── Strawberry (phone) ──────────────────────────┐
│  UI (Compose)                                                          │
│   ChatScreen · ActivityFeed · AssistCard · ModelPicker · Stop          │
│        │ ChatViewModel                                                 │
│  AgentLoop ── ToolRegistry ── web_search · visit · find_on_page       │
│        │                          │ visit                             │
│  GoApiClient (OpenCode Go)     FetchEngine                            │
│        (streaming, tool          ├─ FastFetcher (OkHttp + Jsoup)      │
│         call parsing)           ├─ ChallengeDetector                   │
│        ChatStore (SQLite)       ├─ WebViewEngine (offscreen Chromium) │
│        SecurePrefs (Keystore)   └─ AssistCoordinator → visible WebView │
└────────────────────────────────────────────────────────────────────────┘
   ↑ LLM traffic to OpenCode Go · page traffic to the public web
```

### 3.2 Activity diagram — a full run

```mermaid
flowchart TD
    A[User prompt] --> B[AgentRun starts]
    B --> C{Model streams}
    C -- text delta --> R[Stream answer to user]
    C -- tool_call --> D[Execute tool on device]
    D -- web_search --> F[Scrape lite.duckduckgo]
    D -- visit --> G[Fast HTTP fetch]
    D -- find_on_page --> H[Search cached extraction]
    G --> I{Challenge / 403 / JS-shell?}
    I -- no --> J[Extract text + links]
    I -- yes --> K[Offscreen WebView load]
    K --> L{Challenge detected?}
    L -- no --> J
    L -- yes --> M[⚠ AssistCard in feed: 'tap to help']
    M --> N[User taps → visible WebView → solves]
    N --> J
    F --> O[ToolResult appended to messages]
    J --> O
    H --> O
    O --> P{Step cap 20 hit?}
    P -- no --> C
    P -- yes --> Q[Force final answer]
    C -- final text done --> S[Done: cited answer]
    Q --> S
```

### 3.3 State diagram — AgentRun lifecycle

```mermaid
stateDiagram-v2
    [*] --> Streaming
    Streaming --> ExecutingTool: tool_call complete
    Streaming --> Completed: final text ends
    ExecutingTool --> WaitingHuman: challenge detected
    WaitingHuman --> ExecutingTool: user cleared challenge
    ExecutingTool --> Streaming: tool result appended
    Streaming --> Aborted: Stop pressed
    WaitingHuman --> Aborted: Stop pressed / user cancels
    Completed --> [*]
    Aborted --> [*]
```

### 3.4 State diagram — PageVisit (the two-tier engine)

```mermaid
stateDiagram-v2
    [*] --> FastFetch
    FastFetch --> Extracted: readable HTML
    FastFetch --> WebView: challenge / 403 / empty shell
    FastFetch --> Failed: network error / 15s timeout
    WebView --> Extracted: loaded + settled
    WebView --> Challenge: detector verdict
    WebView --> Failed: 20s timeout
    Challenge --> WebView: user solved in visible WebView
    Challenge --> Failed: user cancels / aborts
    Extracted --> [*]
    Failed --> [*]
```

### 3.5 Sequence — human assist (the differentiator)

```mermaid
sequenceDiagram
    participant M as Model
    participant V as visit tool
    participant W as WebViewEngine
    participant U as User (visible WebView)
    M->>V: tool_call visit(url)
    V->>W: offscreen load
    W-->>V: ChallengeDetector: blocked
    V-->>U: feed card "⚠ stuck — tap to help"
    Note over V,U: run suspended (invariant I3)
    U->>W: taps card → WebView becomes visible
    U->>W: solves checkbox once
    W-->>V: page landed → re-extract
    V->>M: ToolResult: text + links + page_id
    Note over M: run resumes automatically
```

### 3.6 Class diagram — core types

```mermaid
classDiagram
    class ChatViewModel {
        +send(prompt: String)
        +stop()
        +onAssistTapped(requestId: String)
    }
    class AgentLoop {
        +run(prompt: String, model: String, emit: (LoopEvent) -> Unit): AgentResult
        -MAX_TOOL_CALLS: Int = 20
    }
    class GoApiClient {
        +streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult
    }
    class Tool {
        <<interface>>
        +name: String
        +schema(): JSONObject
        +execute(args: JSONObject, ctx: RunContext): ToolResult
    }
    class WebSearchTool
    class VisitTool
    class FindOnPageTool
    class FetchEngine {
        +fetch(url: String, assist: AssistGateway): PageOutcome
    }
    class FastFetcher
    class WebViewEngine {
        +load(url: String, visible: Boolean): ExtractedPage
    }
    class ChallengeDetector {
        +inspect(html: String, status: Int): ChallengeVerdict
    }
    class AssistCoordinator {
        +requestAssist(url: String): AssistOutcome
    }
    class DdgSearcher {
        +search(query: String): List~SearchHit~
    }
    class PageTextExtractor {
        +extract(html: String, baseUrl: String): PageText
    }
    class ChatStore {
        +saveMessage(...)
        +history(): List~ChatMessage~
    }
    class SecurePrefs

    ChatViewModel --> AgentLoop
    AgentLoop --> GoApiClient
    AgentLoop --> Tool
    Tool <|.. WebSearchTool
    Tool <|.. VisitTool
    Tool <|.. FindOnPageTool
    WebSearchTool --> DdgSearcher
    VisitTool --> FetchEngine
    FetchEngine --> FastFetcher
    FetchEngine --> WebViewEngine
    FetchEngine --> ChallengeDetector
    FetchEngine --> AssistCoordinator : via AssistGateway
    FastFetcher --> PageTextExtractor
    VisitTool --> RunContext : page cache
    ChatViewModel --> ChatStore
    ChatViewModel --> SecurePrefs
```

## 4. Tool schemas (exactly what the model sees)

```json
[
  {"type": "function", "function": {
    "name": "web_search",
    "description": "Search the web (DuckDuckGo). Returns up to 10 results with title, url and snippet. Use to get seed URLs; then visit() the promising ones.",
    "parameters": {"type": "object", "properties": {
      "query": {"type": "string"}}, "required": ["query"]}}},
  {"type": "function", "function": {
    "name": "visit",
    "description": "Open a URL and read the page. Returns the page title, its readable text (truncated), up to 30 outbound links, and a page_id usable with find_on_page. If a page fails, skip it and continue.",
    "parameters": {"type": "object", "properties": {
      "url": {"type": "string"}}, "required": ["url"]}}},
  {"type": "function", "function": {
    "name": "find_on_page",
    "description": "Search within a page you already visited, by its page_id. Returns matching lines with context. Cheaper than visiting again.",
    "parameters": {"type": "object", "properties": {
      "page_id": {"type": "string"},
      "needle": {"type": "string"}}, "required": ["page_id", "needle"]}}}
]
```

System prompt (fixed, sent with every run): the agent is told it is a
browsing assistant on a phone; to search once for seeds then chain `visit`
hops via discovered links; to skip failed pages and continue; to prefer
`find_on_page` over re-visiting; and to end with a cited summary. At
step-cap-minus-one it receives an injected notice to wrap up.

## 5. Reuse from Mangosteen

| Reused | Adaptation |
|---|---|
| `GoApiClient` streaming core | add OpenAI `tool_calls` delta parsing (Mangosteen never parses them) |
| `SecurePrefs` (Keystore AES/GCM) | copied as-is |
| Theme palette (deep purple/pink/teal), Compose patterns | copied, trimmed |
| Model catalog | filtered to tool-calling models |

## 6. Risks & mitigations

| Risk | Mitigation |
|---|---|
| DDG markup change / rate limit | scraper isolated in `DdgSearcher`; on failure → error ToolResult; system prompt tells model to fall back to known URLs |
| Cloudflare walls | WebView tier (real Chromium, no automation flags) + human assist |
| Huge/JS-heavy pages eat RAM | 12k extraction cap, 20s budget, one WebView at a time |
| Retail lazy-loaded reviews only partially visible | accepted v1; `interact` tool (scroll/click) planned v1.1 |
| Tool-calling format drift across models | one parser class, fixture tests per provider format |

## 7. Non-goals (v1)

No logins/cookies across runs, no screenshots/vision, no parallel multi-tab
crawling, no Brave/other search APIs, no iOS/desktop, no MCP server/client.

## 8. Planned v1.1

`interact(page_id, action)` tool — scroll-to-bottom / click selector — to
unlock lazy-loaded content (retail review sections, "Next page" buttons).
Design leaves `Tool` open for it; no v1 code anticipates it beyond that.
