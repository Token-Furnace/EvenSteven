# Provider faults: told, never silent

Owner rule (2026-12-23): some faults are the provider's own (voip.ms)
and common to all its users. Gather what we can; wherever
deterministic logic sees something unusual, tell the user. Never
guess, never silent. Tracking issue: #1145. Per-number measurements:
[VOIPMS-NUMBER-BEHAVIOUR.md](VOIPMS-NUMBER-BEHAVIOUR.md) (#1146).

## Detector rules

- A detector is a pure predicate over received metadata: lengths,
  piece counts, arrival timing, content types, refusal categories,
  poll outcomes. It never inspects-guesses content and never joins
  pieces without proof (counter-join rules in #927 are unchanged).
- A surface reuses existing patterns: a cannot-show row in the
  conversation, a line warning in settings (`mailboxProblem`), a
  shade notice, or the reason shown beside a failed row.
- Logs stay category-only: kinds, counts, sizes, timings — never
  message content, never a number.
- When no detector can fire (the delivered data carries no trace),
  the limit is written down as a known limit instead of inventing a
  warning. See "Undetectable" below.

## Signatures

| # | Signature | Deterministic detector | Surface | Status |
|---|---|---|---|---|
| 1 | Long text cut at ~640 chars over SIP, empty-body MESSAGEs for the missing part (TEXTING-MATRIX row 6) | Blank SIP arrival from a sender/line that produced readable text within the burst window (10 min, the `SmsCopies` pairing window) | Placeholder row wording: "Part of this text was lost" instead of the generic cannot-show | #1123 stores the generic row; burst wording is the build step of #1145 |
| 2 | Long text / picture held by voip.ms as MMS, never sent over SIP (#1125) | Line configuration: voip.ms line with neither mailbox topic nor relay | Warning in the line's mailbox row ("Long texts and pictures will not arrive on this line while this is off") next to the switch that fixes it | This branch |
| 3 | Mailbox unreachable, expired, or format-changed (#1142) | Last successful poll per line (`MailboxPlace.lastOkMs`); silence past the 12 h retention, on failed polls and on recovery alike. Wrong-shape posts: non-JSON line, missing text field, webhook rejections in `UNREADABLE_REJECTIONS` | Persistent line warning (`mailbox_gap_warning`, survives recovery until the mailbox changes); cannot-show rows for malformed posts | This branch |
| 4 | Token-route refusal (#738/#949) | Every refusal carries a fixed reason category from #1136 (bad recipient, long-with-picture, picture limits, wordless refusal incl. 401/403) | The failed row shows the reason in plain words; a route change never re-sends a marked attempt | #1136 (verify UI visibility on landing; not duplicated here) |
| 5 | SIM text refused by the strict decoder (#1141) | `IntakeOutcome.Refused`, intake exception, rejected execution in `SmsDeliveryEligibilityReceiver` | Shade notice; Android's own decoder supplies sender/text when it can read them | This branch |
| 6 | Text-less SIP arrival (#1114) | Blank body with a user-meant content type (not typing/delivery chatter), per `SipIncomingMessagePolicy` | Cannot-show placeholder row + shade notice | #1123 |

## Undetectable (documented, no detector)

- A voip.ms webhook `event_type` rename would make every text
  `WRONG_EVENT`, which stays counted-only by design (genuine
  status/open posts share the gate); the count is skipped, never
  shown. Accepted residual from the #1147 independent review.
- While the mailbox switch is off, a persisted gap warning is not
  shown (the off warning takes its place), and switching back on
  mints a fresh topic whose place starts clean — a warning earned
  on the old mailbox does not survive an off/on cycle.

- A provider cut that leaves neither an empty piece nor numbering
  (TEXTING-MATRIX row 6 worst case): the delivered data is a complete-
  looking shorter text. Stays FAIL until a lab repeat finds a trace.
- Non-Latin-1 characters missing from voip.ms's own message list
  (TEXTING-MATRIX L3): detectable only by comparing two copies
  (mailbox vs list), which no single delivered copy proves.
- Pieces joined wrongly after two neighbouring losses (#927 known
  limit): the joiner's own rules are the detector; the counter stays
  visible on unjoined pieces.

## Known voip.ms limits to state where they bite (no detector)

2048 characters; over 160 goes as MMS; at most 3 files and about
1.2 MB per message; US/Canada numbers only; 100 API messages a day
(TEXTING-MATRIX L1). Composer hints already state the 160/2048
limits per route (#949 in #1136).
