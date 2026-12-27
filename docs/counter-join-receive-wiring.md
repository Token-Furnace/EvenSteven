# Long SIP texts as "(n/m)" pieces: how it is wired (#747)

Applies to the plain SIP MESSAGE line only (RFC 3428). A line whose provider
service carries long texts itself, carrier SMS and MMS never use it. The pure
logic is in `feature-api`, package `org.evensteven.counterjoin`; it has no
Android or engine imports. Names below are symbols, not line numbers, so that
this page stays true when files move.

## Sending

| Step | Where |
|---|---|
| Split the text; refuse more than 20 pieces | `CounterJoinSplitSeam.planPieces`, called in `UnifiedCallCoordinator.sendSipMessage` |
| Offer plain characters when that saves pieces | `UnifiedCallCoordinator.counterJoinOffer`, `CounterJoinOfferDialog` |
| Store ONE row with the whole text (id prefix `cj:`) before the first piece leaves | `UnifiedCallCoordinator.sendCounterJoinPieces` |
| Send the pieces one at a time | `CounterJoinSender`, around the pure `CounterJoinSequencer` |
| Store "k of m sent" in that row; the bubble shows it only after a stop | `UnifiedCallCoordinator.recordCounterJoinProgress` |

Rules `CounterJoinSender` keeps:

- The next piece leaves only after the final answer to the previous one plus
  the spacing (`CounterJoinPaceConfig.spacingMs`, 5 s, not measured yet).
- One long text at a time per line and recipient. Pieces carry no message id,
  so interleaved texts with the same m would be joined wrongly.
- Nothing is resent automatically. A retry by the user sends the whole text.
- The lock is never held while the engine or the row store is called.
- An exception from the engine counts as "no answer": nobody knows whether the
  piece left. It does not block the next text.
- `CounterJoinPacer` counts every piece per line and per recipient: 20 in a
  minute, 40 in ten minutes, 120 in an hour, 1000 in a day. A refusal stops the
  text and is shown. The counts are in memory and start at zero with the app.

What the row shows:

| Situation | Status |
|---|---|
| Pieces still to be sent | QUEUED; the bubble shows "Sending" |
| Last piece handed to the engine | SENDING |
| Every piece accepted by the server | SENT |
| A piece refused, failed or unanswered, later pieces not sent | FAILED, "k of m sent" and the reason |
| Only the last piece has no answer | UNKNOWN; a late answer may still settle it |
| App restarted while QUEUED | FAILED, "k of m sent" (`SipMessageOutcomePolicy.afterRestart`) |
| App restarted while SENDING | UNKNOWN |

## Receiving

Every piece is stored as its own row, unchanged. Joining is only a presentation
of the stored rows and can be recomputed at any time.

| Step | Where |
|---|---|
| Join complete sets | `joinPresentation` in `CounterJoinJoiner.kt` |
| Show one bubble in the thread | `toJoinPresentedItems` in `MessagesMapping.kt`, used by `MessageThreadSheet` |
| Notification: the piece, then the joined text when the set completes | `JoinNotificationPolicy` |
| Messages-list preview: the assembled message when the latest row joins a completed set, else the piece with its counter | `JoinNotificationPolicy.notificationBody`, applied in `VoipMessageRepository.refreshConversations` |
| Delete a joined bubble: all its piece rows | `resolveDeleteMessageIds` |

- A candidate ends with ` ?(n/m)`, 1 <= n <= m <= 20 and m >= 2.
- Only incoming `SIP_SIMPLE` rows of the same sender, line and m can join, each
  n exactly once, at most 120 s between consecutive pieces.
- Pieces show as they arrive. When all of 1..m are there they join, in any order
  of arrival. Pieces that came as 1, 2 ... m go first; piece 1 starts a new set.
- A set that came out of order joins only without a competitor: another piece of
  the same sender, line and m within 120 s before or after it keeps it separate,
  except a piece 1 after it (the next text) or a set joined in order — and except
  when the chunk itself starts with a piece 1: a following piece 1 then makes
  the parse ambiguous (the next text may be complete out of order with pieces
  already inside this chunk), so the run stays separate.
- In an open thread the pieces slide into order and grow into one bubble
  (`rememberJoinStages`). With animations off in Android they join at once.
- Long press on a joined bubble shows the original pieces (`originalPiecesOf`).
- A set that never completes stays as separate bubbles with visible counters.
- The text is not trimmed or normalised.

## Known limits

- The composer trims whitespace at the start and end of a text before it is
  split. Inside the text every character is kept.
- Pieces carry no message id. If text A loses its end and the next text B with
  the same m loses its start, all within 120 s, the start of A can still join
  the end of B. So can two texts sent at the same time from two devices of one
  sender.
- If text A loses piece 1 and the rest is followed by piece 1 of B with the same
  m, the two look like one text that came out of order and show joined until the
  next piece of B arrives, which takes them apart. If that piece is lost too, the
  wrong join stays. The original pieces can always be opened.
- A chunk that starts with piece 1 and is followed within 120 s by another
  piece 1 of the same sender, line and m never joins out of order, even when
  both texts are complete: the overlapping windows cannot be told apart. Two
  back-to-back out-of-order texts that both start with piece 1 therefore stay
  as separate pieces (no wrong text is shown). Once the following text
  completes in order it breaks the run and the first text can join.
- A wake lock with a time limit is held between pieces, so that a sleeping phone
  does not stretch the gap past 120 s. If Android stops the app, the row shows
  "k of m sent" as failed at the next start.
- The row of a long text is stored before the first piece leaves. If it cannot be
  stored (full disk, closed store, running import), nothing is sent.
- The baresip port of this app does not support SIP MESSAGE. The text is then
  refused visibly with "0 of m sent".
