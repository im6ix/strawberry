# Multi-Agent Phase 7 — UI Polish & Remaining Surfaces

Spec: `docs/superpowers/specs/2026-12-23-strawberry-multi-agent-design.md`
Depends on: Phases 1–6
Status: Not started

## Output

The agents app has a complete, coherent UI rather than only the minimal functional screens from earlier phases:

- Main chats page: clear agent/group identities and avatars on thread cards, `+` creates a new agent, easy group creation, sensible ordering/labels, and the account/settings bar.
- Agent chat: header with avatar/name (or group title/members), visible speaker attribution whenever multiple agents speak, per-agent `New chat` threads, and the existing attachments/edit/delete/model controls working in the new context.
- Agent profile/management: see and edit name, avatar, description, instructions, model; view an agent's threads; delete non-Strawberry agents (with store cleanup); Strawberry cannot be deleted.
- Group management: create groups, add/remove members, edit title.
- Approvals: polished inline approval cards with options, state transitions (pending/answered/expired/cancelled), notification tap-through, and a clear expired/cancelled treatment.
- Memory: a Memory screen showing shared memory and each agent's own memory (with source/time), allowing edit and delete; no approval needed.
- Settings: clearing history behaves correctly with main threads/agents; existing schedule/background settings continue to work.
- Visual/accessibility pass across new surfaces matching the existing theme/typography and accessibility patterns.

## What to do

- Replace the minimal placeholder UI from Phases 1–6 with the full screens/flows; keep functional tests and flows covered by UI tests.
- Add the Memory screen and agent/group management surfaces on top of the stores/APIs built earlier.
- Add avatar rendering (emoji + color, optional photo override) consistently across Home, chat, approvals, memory, and profiles.
- Polish approval cards/notifications and expired/cancelled states; ensure badges/statuses reflect Read/answered/source counts correctly.
- Remove legacy single-chat UI leftovers, old navigation assumptions, and temporary compatibility shims added during earlier phases.
- Verify clearing history, deep links from notifications, and schedule delivery still work in the final UI.

## Not in this phase

Any new runtime/backend semantics not already built in Phases 1–6 (if a gap is found, add it to the owning phase plan or a small follow-up fix, not silently in UI).

## Done when

A user can create and manage agents and groups, talk to them, understand who is speaking, manage approvals, view/edit memory, and use all earlier features entirely through a polished, accessible UI that matches the app's design.
