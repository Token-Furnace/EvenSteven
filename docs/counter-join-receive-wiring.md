# Counter-join receiving-side wiring contract (cellular lane, doc slice)

Slice: SUBAGENT JOIN-DOCREV (receive-path wiring contract doc + independent spec review).
Feature tracking: counter-join #747. Spec: `COUNTER-JOIN-spec.md` (sha256 2ec1666235ea8aa7f6ca28ecfe5a105ee5b40470cb8107ccbe2e4306d13a00d8).
Rules: `RULES.md` (joiner slice rules + API contract). Brief: `brief-join.md`.

This document is a **wiring contract only**. It does not modify `app/` code; it names the exact receive-path call sites and specifies the seam through which the joiner slice API is consumed. The wiring seat job (lead-sequenced) performs the actual edits.

## 1. Joiner slice API (consumed, engine-neutral)

Package: `org.evensteven.counterjoin` (module `feature-api`, JVM `java-library`, JUnit4, zero Android/engine imports).

Single source file: `feature-api/src/main/kotlin/org/evensteven/counterjoin/CounterJoinJoiner.kt`.

Contract (from `RULES.md`):

- `data class JoinRow(val id: String, val sender: String, val line: String, val body: String, val timestampMs: Long, val incoming: Boolean = true)`
- `data class Counter(val n: Int, val m: Int)`
- `data class CounterSplit(val counter: Counter, val payload: String)`
- `fun counterOf(body: String): Counter?` — null when not a candidate (bounds included).
- `fun splitCounter(body: String): CounterSplit?` — null when not a candidate; `payload = body` minus matched suffix.
- `fun counterSuffix(body: String): String?` — the matched suffix text (space+counter or counter) or null.
- `data class JoinedSet(val pieceRowIds: List<String>, val text: String, val timestampMs: Long)` — `pieceRowIds` in n=1..m order.
- `sealed interface JoinItem { data class Message(val rowId: String) : JoinItem; data class Joined(val set: JoinedSet) : JoinItem }`
- `fun joinPresentation(rows: List<JoinRow>): List<JoinItem>`.

Candidate rule (spec line 15 / RULES "Candidate"): body ends with regex ` ?\((\d{1,2})/(\d{1,2})\)$`, captured n,m plain ASCII digits, bounds `1 <= n <= m <= 20` and `m >= 2`. Match anchored at end of body; removal deletes exactly the matched suffix (one leading space + counter when the space is there, counter only when not). Whitespace before the matched suffix belongs to the payload; no trimming/normalisation; CRLF/LF/tabs untouched; empty payload allowed.

State machine + presentation per `RULES.md` "Join state machine" and "Presentation": pure over rows in arrival order; open sets keyed by `(sender, line, m)`; 120 s window between consecutive arrivals; expiry leaves pieces untouched; presentation replaces piece rows by one `Joined` at the piece-1 row's position.

## 2. Receive-path call sites (named; exact lines to be verified in worktree)

Source tree root (worktree): `.../leads/cellular/work/wcounter-join` (branch `counter-join/join`, @ a283877c). The doc seat could not read the source in its sandbox; paths/roles come from `brief-join.md`; exact file:line numbers were verified by the slice lead against the worktree (table below).

| # | Site | File | Role |
|---|------|------|------|
| 1 | `UnifiedCallCoordinator.onSipMessageReceived` (override fun) | `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt` **:3140** (body :3140-3160) | Entry point for incoming SIP MESSAGE. Collect candidate rows here: sender = canonical remoteAddress, line = accountId, body, timestampMs; construct `JoinRow(id, sender, line, body, timestampMs, incoming=true)` and persist via `VoipMessageRepository.recordIncoming`. Brief cited ~line 2625 in its base; at a283877c the override fun is :3140. |
| 2 | `VoipMessageRepository.recordIncoming` | `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt` **:44** (override fun :44, body :46-63) | Persists the incoming row (sender, line, body, timestamp). Stored rows are the debug-mode source of truth; join is a presentation of these rows, never destructive. |
| 3 | Messages UI mapping | `app/src/main/java/org/evensteven/phone/ui/messages/MessagesMapping.kt` (pure mapping) and `MessagesConversation.kt` **:251-253** bubble `Text(item.body)`, **:359** dialog body, **:373** `.clickable { onCopy(item) }` copy affordance; thread rows load `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt` **:1519** `app.voipMessageRepository.getMessagesForThread(threadKey)` | Per-thread refresh: load stored rows for the thread, call `CounterJoinJoiner.joinPresentation(rows)`, map `JoinItem` to bubbles; copy-from-bubble is the `onCopy(item)` path (:373) and must yield the same bytes. |
| 4 | `SipForegroundService.showIncomingMessageNotification` | `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt` **:658** `fun showIncomingMessageNotification(`; call site `UnifiedCallCoordinator.announceIncomingMessage` :3152-3163 | Notification surface; shows joined text once a set completes (policy only). |
| 5 | Debug mode storage | Stored rows: `core-messaging/src/main/kotlin/org/evensteven/phone/messaging/VoipMessageStore.kt` **:46** `fun getMessagesForThread(threadKey, limit=200)`; impl `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt` **:123**; load `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt` **:1519** | Where stored rows surface for debug mode; original pieces stay stored and are shown there (pieces with counters, regardless of presentation join state). |

## 3. Wiring seam specification

### 3.1 Candidate row collection (site 1 + 2)

- On incoming SIP MESSAGE in `UnifiedCallCoordinator.onSipMessageReceived`, after decoding, build a `JoinRow` and call `VoipMessageRepository.recordIncoming(row)`.
- `incoming` defaults to `true`; set `incoming = true` for received messages. Only incoming rows participate in joining.
- Preserve `timestampMs` from the message arrival (stable arrival order; ties keep input order). Do not synthesise or normalise.
- Do not pre-filter by candidate-ness at collection time; `counterOf`/`splitCounter` are evaluated at presentation time so debug mode and reversibility hold. (Optional: cache not required.)
- Candidate-ness is determined solely by the suffix regex + bounds; a body with counter-like text mid-body is not a candidate.

### 3.2 `joinPresentation` call site (site 3)

- In `MessagesMapping`/`MessagesConversation`, on every thread refresh, load the thread's stored rows via `VoipMessageStore.getMessagesForThread(threadId)` (or repository rows), convert each to `JoinRow`, and call:
  - `val items = CounterJoinJoiner.joinPresentation(rows)`
- Map:
  - `JoinItem.Message(rowId)` -> normal bubble rendering the stored row's body verbatim (counter visible).
  - `JoinItem.Joined(set)` -> single bubble with text = `set.text`, timestampMs = `set.timestampMs`, referencing `set.pieceRowIds` (in n order) for debug/trace.
- Ordering: non-joined rows keep relative order; a completed joined set replaces its piece rows by one `Joined` at the piece-1 row's position; other rows between pieces keep order around it.

### 3.3 What replaces bubbles

- Until a set completes: pieces shown as they arrive, normal bubbles, counters visible.
- On completion: pieces replaced by the joined bubble (timestamp = piece-1's).
- If a set never completes (missing piece, duplicate n, window violation, second set at piece 1): pieces stay as they arrived, untouched, counters visible. No guessing, no joining across different m, no dropped text.

### 3.4 Original pieces stay stored; debug mode shows them

- `recordIncoming` persists every piece row. `VoipMessageStore.getMessagesForThread` surfaces them.
- Debug mode renders stored rows (pieces with counters) regardless of presentation join state.
- Join is a presentation of stored rows and is reversible: recompute `joinPresentation(rows)` from stored rows at any time; no destructive mutation of stored data.

### 3.5 Notification (policy only, site 4)

- `SipForegroundService.showIncomingMessageNotification` shows the joined text only once a set has completed (i.e., when `joinPresentation` yields a `Joined` for that thread whose piece rows are all present). Until then it shows the piece body with counter (normal incoming message notification).
- Do not notify for partial/incomplete sets; do not collapse multiple pieces into a notification before completion.
- This is policy only in this slice; implementation lands with the wiring seat job.

### 3.6 Whitespace-faithful rendering policy

- Bubble text (both piece bubbles and joined bubble) is rendered byte-identically to the stored/joined text: no collapsing of runs of spaces, no trimming, no normalisation of LF/CRLF/tabs, blank lines preserved.
- Copy from the bubble yields the same UTF-8 bytes.
- Applies to notification text too (joined text once complete).
- The joiner already preserves bytes (`splitCounter` payload = body minus matched suffix only); rendering must not alter them.

## 4. Open items / verification

- Exact line numbers for the five call sites: VERIFIED by the slice lead against worktree wcounter-join @ a283877c (table above carries file:line; `onSipMessageReceived` override fun :3140, `recordIncoming` :44, bubble Text :251-253 / onCopy :373 / thread load MainActivity :1519, `showIncomingMessageNotification` :658, `getMessagesForThread` core-messaging :46 impl :123).
- `VoipMessageStore.getMessagesForThread` signature and thread-id mapping to `JoinRow.sender`/`line` must be confirmed by the wiring seat job.
- Notification policy implementation deferred to wiring seat job.
- PART B (independent spec review of `feature-api/.../CounterJoinJoiner.kt` + tests) could not be performed: those files were not present at start in this environment. Per brief, re-run when they land; review criteria and checklist are in FINDINGS.md / to be applied then. Gradle `:feature-api:test` could not be run (no project present; builders not reachable from this VM) — record refusal; retry when capacity returns; never run gradle in the leads VM.

## 5. Commit

Deliverable: `docs/counter-join-receive-wiring.md` on branch `counter-join/join` (commit, do not push). This environment could not commit to the worktree (not present); the file is provided in the job folder for the lead to place/commit.