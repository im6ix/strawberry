# Strawberry Browser Automation, Credential Vault, and Small Fixes Design

Date: 2026-12-29
Status: Approved design, step-by-step implementation tracked in AGENTS.md

## Goal

Make the agent actually able to use the in-app browser to sign in to saved sites, click through pages, fill forms, check what is new, and report the result. Also fix three smaller issues found while using the app:

- Agent replies use too many em dashes.
- A reminder created inside a secondary thread under the main Strawberry chat was delivered to the main chat instead of that thread.
- Delivered reminders used a non-popup notification that the user missed.

The browser work keeps the app's existing shared WebView architecture rather than adding an accessibility service, an external browser, or screenshot-based automation.

## Agreed decisions

- Build browser control on the existing shared Android WebView (option 1).
- Use Playwright-style semantic snapshots with roles, accessible names, and short refs such as `button "Next page" [ref=e4]`.
- The agent sees the page through deterministic browser tools, not screenshots.
- Keep v1 to the core actions: snapshot, click, type, select, check/uncheck, press key, scroll, back, forward, and refresh.
- Do not add file uploads, downloads, multiple tabs, PDF handling, or arbitrary JavaScript execution in v1.
- Credentials are keyed by service name, not by a website URL. Each entry stores the service name, username, password, and an optional list of allowed hosts.
- A saved login may only be used on a host that is allowed for that entry. An unknown host raises an approval card showing the exact host, with Allow once, Always allow on this host, and Cancel.
- Do not store TOTP secrets. Any 2FA, passkey, CAPTCHA, or SSO step that cannot complete automatically hands off to the user.
- Passwords must never lie around: encrypted at rest with Android Keystore, never displayed back, never sent to the model, never written to chat, memory, logs, notifications, tool results, schedule baselines, or the clipboard.
- Keep the small fixes separate from the vault and browser work so they can be verified on their own.

## Scope

### In scope

- Encrypted credential vault with a Settings screen to add, edit, and delete entries and manage allowed hosts.
- `list_logins` and `sign_in` agent tools.
- Browser semantic snapshot and action tools using the shared WebView.
- Foreground visible browser interaction and background headless interaction.
- Domain approval for saved logins.
- Foreground and background handoff for 2FA, passkey, CAPTCHA, or blocked embedded SSO.
- System prompt updates for browser use, saved logins, safe credential handling, and no em dashes.
- Fix reminder thread targeting and heads-up notification importance.

### Out of scope for v1

- Accessibility service automation of Chrome or another installed browser.
- Screenshot or vision-based clicking.
- TOTP storage, SMS reading, passkeys, or automatic CAPTCHA solving.
- File uploads, downloads, multiple tabs, PDF parsing, or browser extension support.
- Arbitrary JavaScript execution by the model.
- Desktop sync, cloud vaults, or credentials leaving the device.
- Controlling canvas apps, closed shadow DOM, or cross-origin iframes. These hand off to the user when they block a task.

## Part 1: Browser automation and credential vault

### Vault

#### Data model

Each vault entry has:

- `id`: stable local id.
- `serviceName`: user-visible name used by `sign_in`, unique ignoring case and surrounding whitespace.
- `username`: stored for form filling, not returned to the model.
- `password`: stored only as AES-GCM ciphertext with a fresh IV per encryption.
- `allowedHosts`: list of exact hostnames where this login may be used, for example `portal.uni.edu` and `sso.uni.edu`.
- `createdAt` and `updatedAt`.

Metadata and ciphertext live in app-private storage. No plaintext password is ever written to disk. The encryption key uses a dedicated Android Keystore alias separate from the API key alias. If decryption fails or the ciphertext was tampered with, the entry is treated as unusable and the tool returns a generic failure without exposing bytes or key details.

Cloud backup and device transfer remain disabled by the existing manifest and data extraction rules.

#### Vault screen

Reachable from Settings under Storage and privacy as "Vault".

- Lists saved entries by service name and allowed hosts.
- Add entry: service name, username, masked password, optional allowed hosts.
- Edit entry: service name, username, allowed hosts. The password field starts blank and is left blank to keep the existing password. Entering a new password replaces the old one.
- Delete entry with confirmation.
- Saved passwords cannot be revealed or copied through the UI.
- The allowed hosts list can be edited directly or changed by approving a new host during `sign_in`.

### Browser engine and semantic snapshot

`AndroidWebViewEngine` remains the single shared WebView engine for foreground and background runs. Extend it with snapshot, action, and login operations. The WebView runs real Chromium, so pages behave as they do in a mobile browser.

#### Snapshot

A snapshot returns a compact semantic view of the visible page:

- Page title and current URL.
- Headings, readable text blocks, lists, and tables in page order.
- Visible interactive elements with role, accessible name, current value where appropriate, checked/selected/disabled state, and a short ref such as `e4`.
- Password field values are never included in a snapshot, even as a masked string.

Roles and names are derived from semantic HTML and ARIA attributes, for example `button`, `link`, `textbox`, `combobox`, `checkbox`, `radio`, and `heading`. The snapshot style mirrors Playwright MCP:

```text
page "Student portal" https://portal.uni.edu
heading "Overview"
link "Grades" [ref=e3]
button "Sign in" [ref=e1]
textbox "Email" [ref=e2]
```

Snapshot rules:

- Only visible, non-disabled elements that a user could act on are given refs. Hidden menus and `display:none` elements are omitted.
- Refs are stored in a page-side map and are valid only until navigation or a new snapshot replaces them.
- Open shadow roots and same-origin iframes are included where JavaScript can traverse them.
- Cross-origin iframe content, canvas content, and closed shadow DOM are reported as unsupported content, not as clickable refs.
- Long page text is truncated with the existing page budget rules so snapshots stay inside the model context.

#### Actions

The browser tool supports v1 actions:

- `snapshot`: load or inspect the page, then return the semantic snapshot.
- `click`: click the element for the given ref.
- `type`: focus a text field, optionally clear it, enter text, and dispatch real input and change events.
- `select`: choose a dropdown option by visible label or value, dispatching change events.
- `check` and `uncheck`: toggle checkboxes or radios.
- `press`: send a key such as Enter, Escape, or Tab to the focused element.
- `scroll_up`, `scroll_down`, and `scroll_to_bottom`: scroll the page and return a fresh snapshot.
- `back`, `forward`, and `refresh`: navigate the shared WebView history and return a fresh snapshot.

Action rules:

- Resolve the ref from the current page map. If the ref is missing or stale, return a tool error telling the agent to take a new snapshot.
- Scroll the element into view and verify it is visible and enabled before acting.
- Wait for navigation or DOM changes to settle after the action instead of relying on a fixed sleep.
- Links that try to open a new tab open in the same WebView, because v1 has no tabs.
- Return a fresh semantic snapshot after actions that change the page.
- In a foreground chat, driving the browser opens the in-app browser tab so the user can watch or take over. In a scheduled run, the same operations run headlessly in the shared WebView.

### Agent tools

Keep `visit` and `find_on_page` for fast page reading. Replace the current limited `interact` tool with the tools below. Browser, vault lookup, and sign-in tools are available in both foreground chats and scheduled background runs (schedule management tools remain unavailable in scheduled runs as before).

#### `browser(page_id, action, ref?, text?, option?)`

- `page_id`: page handle returned by `visit` or the latest browser action.
- `action`: one of the actions listed above.
- `ref`: element ref from the latest snapshot for element actions.
- `text`: text to type for `type`.
- `option`: option label or value for `select`, key name for `press`.
- Returns either an error or a result containing `page_id`, URL, title, the fresh semantic snapshot, and a short note describing what happened.
- Does not expose HTML source or run model-supplied JavaScript.

#### `list_logins()`

- Returns saved service names and their allowed hosts only.
- Never returns usernames, passwords, or ciphertext.

#### `sign_in(page_id, service)`

- Operates on the page identified by `page_id`, loading it in the shared WebView if needed.
- Resolves the vault entry by service name, ignoring case and outer whitespace. A missing entry returns a clear error and the agent may call `list_logins` or tell the user to add it in Settings > Vault.
- Checks the current page host against the entry's allowed hosts.
- If the host is not allowed, raises a domain approval card: "Use your <service> login on <exact-host>?" with Allow once, Always allow on <host>, and Cancel. Always allow adds the host to the entry before continuing. Cancel stops the sign-in attempt and the run follows the existing approval cancel behavior.
- Decrypts username and password only in memory inside the tool. Fills the login form using semantic field detection, dispatching native input and change events so JS frameworks accept the values. Handles a two-step username-then-password flow by submitting the username step and waiting for the password step.
- Submits the form by clicking the sign-in control or pressing Enter.
- Waits for navigation or page settle, detects 2FA, passkey, CAPTCHA, and SSO prompts, and hands those off to the user instead of retrying.
- If the page has no login form, returns `no_login_form` without submitting anything. This also covers the case where the user is already signed in and the agent can simply keep reading the page.
- On success returns `signed_in` or a similarly clear non-secret status. If the login form remains or the site shows an error, returns a generic `sign_in_failed` style result without including the password, username, or raw page exception.
- Flushes the WebView cookie store after login so the authenticated session is available to later `visit` calls and scheduled runs.

### Sessions and background handoff

All browser work shares the app's WebView cookie jar and site storage, and fast fetches continue to use `WebViewCookieJar`.

- A login completed in the in-app browser stays signed in for later `visit` calls and scheduled checks until the site session expires.
- Foreground runs use the existing Assist screen when a site needs 2FA, passkey, CAPTCHA, or blocked SSO. The run waits while the user finishes.
- Background scheduled runs cannot show the Assist screen directly. When they hit a handoff condition, the run parks using the existing checkpoint and approval system, sets run status to parked, and creates a browser handoff approval whose payload includes the target URL and reason. A high-importance notification and approval card tell the user to open the browser to finish sign-in.
- The approval card and notification open the shared in-app browser on the target URL. The card offers a way to open the browser without answering, plus Continue and Cancel actions. After the user finishes signing in, Continue answers the approval and the parked run resumes with a fresh WebView that shares the saved session cookies. Cancel cancels the parked run.
- If the user cannot complete sign-in, the run resumes with a short failure result so the agent can report that the check could not be completed rather than hanging.

### System prompt changes

Update browser guidance so the agent knows it can act:

- It can use the `browser` tool to inspect elements, click, type, select, check, press keys, scroll, and navigate.
- It can use `sign_in` with a saved service name when a page needs a login. It must never ask the user to type a password into chat. If no login is saved, it tells the user to add one in Settings > Vault.
- It must not try to bypass 2FA, passkey, CAPTCHA, or SSO. The handoff flow handles those.
- It must not claim success until a tool confirms it.

Update style guidance:

- Remove every em dash from prompt text and prompt templates, including teammate directory formatting and guidance examples.
- Add an explicit rule: "Never use em dashes. Use commas, periods, or parentheses instead."
- Keep the existing concise, human texting style.

### Security and error handling

- Vault metadata and encrypted passwords live only in app-private storage with backup and device transfer disabled.
- Password decryption happens only inside `sign_in` for the duration of filling the form. Decrypted secrets must not be stored in long-lived fields, page cache, loop checkpoints, logs, or tool results.
- Disable WebView form data saving. Clear filled password fields after submit where the page keeps the form mounted.
- Never put secrets into exception messages, approval cards, notifications, memory, schedule baselines, or chat transcripts.
- Credential use is limited to exact approved hosts. There is no wildcard domain matching in v1.
- The model cannot supply a target host or URL to `sign_in`; the target comes from the loaded page and is checked against the vault entry.
- The model cannot request arbitrary JavaScript. Only the fixed action vocabulary is exposed.
- Missing refs, stale refs, unsupported content, load timeouts, missing login forms, and domain mismatches all return safe tool errors that let the agent continue or hand off.

### Testing

- Vault store round-trips entries, rejects tampered ciphertext, never writes plaintext passwords to prefs, enforces unique service names, and matches hosts exactly.
- Vault screen allows add, edit, delete, allowed host edits, and never reveals saved passwords.
- Snapshot extraction produces roles, names, states, and refs; omits hidden and disabled elements; handles open shadow DOM and same-origin iframes where the test runtime supports them.
- Browser action tests cover click, type with input events, select, check/uncheck, press key, scroll, back/forward/refresh, stale refs, and same-WebView handling of new-tab links.
- `sign_in` tests cover allowed host success, new host approval with allow once and always allow, cancel, missing service, no login form, two-step username/password, existing 2FA detection handoff, cookie flush, and no secret leaked in any result.
- Background handoff tests cover parking a scheduled run, creating the handoff approval and notification, resuming after Continue with preserved cookies, and cancelling.
- Agent tool tests verify `list_logins` never returns usernames or passwords and `sign_in` results never contain secrets.
- System prompt tests assert no em dash appears in rendered prompts and the no-em-dash rule is present.
- Existing browser, schedule, approval, and notification tests continue to pass.

## Part 2: Small fixes

### Reminder thread targeting

Problem: `schedule_create` currently resolves the delivery thread to the owning agent's main thread, so a one-time reminder created in another direct thread under the main Strawberry chat is delivered to the main chat.

Fix:

- In `ScheduleCreateTool`, target the current thread from `RunInfo.threadId` (falling back to `chatId`) instead of the agent's main thread.
- Keep group threads rejected.
- Store both `agentId` and `threadId` as the current thread so background runs use the same owner and deliver to the same thread.
- Keep notification deep links pointed at `schedule.threadId`, so tapping the reminder opens the thread where it was created.
- Add a test that creates a schedule from a secondary direct thread of the main Strawberry agent and asserts the schedule and delivered message target that thread, not the main thread.

### Heads-up notification for reminders and handoffs

Problem: scheduled update notifications use a channel with `IMPORTANCE_DEFAULT`, so Android does not show a heads-up popup and the user missed a reminder.

Fix:

- Move scheduled update notifications to a new channel id with `IMPORTANCE_HIGH` so Android shows a heads-up notification. Use a versioned channel id because Android does not allow raising the importance of an existing channel.
- Also move approval notifications to a new high-importance channel id, because background 2FA handoffs rely on an approval notification being noticed.
- Set high priority for pre-Oreo notification builders as well.
- Remove the old default-importance channels when creating the new ones so stale settings do not linger.
- Keep permission checks, foreground-active-chat suppression, tap deep links, and posted-id cancellation behavior unchanged.
- Update notifier tests to assert high channel importance, high pre-O priority, deep link chat id, and notification cancellation.

## Acceptance criteria

- User can add a service name, username, password, and optional allowed hosts in Settings > Vault, and saved passwords are never displayed or stored in plaintext.
- Agent can call `list_logins`, call `sign_in` on a saved login, approve a new host once or always, and continue after a successful login without ever seeing the password.
- Agent can take a semantic snapshot, click, type, select, check, scroll, and navigate pages through the shared in-app browser, with refs expiring after navigation.
- Scheduled checks can sign in, navigate a signed-in site, compare what is new, and report to the thread where the schedule was created.
- If a scheduled run hits 2FA, passkey, CAPTCHA, or blocked SSO, it parks, posts a heads-up handoff notification, and resumes after the user signs in through the shared browser and continues.
- Agent prompts and replies no longer contain em dashes because the system prompt forbids them and contains none.
- A reminder created in a secondary thread is delivered in that thread, and its notification appears as a heads-up popup.
