# v1.2.0 texting matrix: SIM and SIP, both directions

Scope (owner, 2026-12-22): solid texting between SIM and SIP lines, with
accurate multi-part texts and pictures. "SIM" is the S25 with the non-Play SMS
build ([SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md)). "SIP" is a voip.ms line.

- **PASS**: proven on a phone, with a record. It must be repeated on the
  release candidate; builds are named under "Records".
- **OPEN**: not proven yet. **FAIL**: seen to go wrong.
- **NOT POSSIBLE**: the carrier or provider does not support it.

"Relay" is a SIP line with the voip.ms message relay ([MESSAGE-RELAY.md](MESSAGE-RELAY.md)).
A SIP line can also send with its own voip.ms 3CX token and needs no message
server of the owner's own for sending (L4); receiving then stays on the
number's 3CX webhook, by mailbox or by relay.

| # | Case | SIM to SIP | SIP to SIM |
|---|---|---|---|
| 1 | Short text, plain letters | PASS (R1), received at voip.ms; showing it in the app's SIP thread is OPEN | PASS into the app (R7), sent by script; from the app OPEN |
| 2 | Short text with accents or emoji (70 per part) | PASS (R7), received at voip.ms exactly as sent | PASS into the app (R7), sent by script; from the app OPEN |
| 3 | Long text: complete, in order, once | PASS (R2, 6 parts, plain letters), received at voip.ms; app's SIP thread OPEN | Relay: OPEN. No relay: OPEN, needs #927 |
| 4 | Long text with accents or emoji; part count shown is the count sent | 2 parts (110 characters): PASS (R8). Over 160: FAIL in the voip.ms message list (L3). Part count: OPEN | 191 characters with emoji, sent as MMS: PASS into the phone's store (R8). 135 characters: PASS into the app (R7), sent by script. Part count: OPEN |
| 5 | Lengths at the edges: 160/161, 306/307, 70/71, 134/135 | 160: PASS (R7). 161, 307: PASS (R8). 70/71, 134/135, 306: OPEN | 70, 135, 160: PASS (R7). 161 and 307 arrived complete, but as MMS (L1), so they do not prove that SMS parts are joined. 71, 134, 306: OPEN |
| 6 | Long incoming text on a SIP line without a relay | FAIL (R3): separate pieces, cut at 640 characters. #927 joins only numbered pieces, so it does not fix texts from ordinary phones. Use a relay. An empty piece now shows as a "cannot show" row instead of being dropped (#1114), so a missing part is visible; a cut with no empty piece and no numbering is still undetectable in the delivered data | not applicable |
| 7 | One picture with text | PASS (R4), and from the app without text (R8), received at voip.ms; app's SIP thread OPEN | PASS into the app (R4), sent by script; from the app OPEN |
| 8 | Picture over the size limit is made smaller, or refused with a reason | OPEN | OPEN |
| 9 | Large picture arrives at full quality | OPEN | NOT POSSIBLE to promise: a large picture was shrunk or lost between voip.ms and the SIM (R5) |
| 10 | Picture on a SIP line without a relay or token | NOT POSSIBLE: voip.ms sends no SIP MESSAGE for MMS (R5) | NOT POSSIBLE, same reason; the app must say so |
| 11 | Several pictures in one message | OPEN | OPEN, at most 3 files (L1) |
| 12 | Group message | Send: PASS on an older test build (R6), OPEN on this one. Receive: OPEN | Receive: shown as a private one-to-one message (L5) |
| 13 | Refused send shows as failed, with Retry | OPEN on a phone (#932) | OPEN on a phone (#933) |
| 14 | One part refused: the whole text shows as failed | OPEN; a carrier cannot be made to do this on demand, so unit tests are the proof (#932) | not applicable |
| 15 | No answer shows as "not confirmed", and nothing is resent by itself | OPEN | OPEN |
| 16 | Delivered is shown only after a delivery report | PASS (R1, R2) | OPEN: voip.ms gives no handset report for some long texts |
| 17 | Picture download fails: shown, and Retry works | OPEN | OPEN |
| 18 | App killed during a send: true state afterwards, sent once | OPEN | OPEN |

## Limits

- **L1, voip.ms:** 2048 characters; a text over 160 characters goes as MMS;
  at most 3 files, about 1.2 to 1.3 MB; only US and Canadian numbers; 100 API
  messages a day. Source: voip.ms wiki page "SMS-MMS", read 2026-12-22 through
  a search summary because the page itself refused the request. Check it by hand
  before quoting it to users.
- **L2, voip.ms group messages:** an old post in its forum says group messages
  are not supported; the wiki is unclear. Ask voip.ms or test before promising.
- **L4, token route without our own message server:** a voip.ms line with its
  3CX sending token and sending number sends straight to voip.ms; no relay of
  the owner's own is needed for sending. The token cannot fetch, so receiving
  stays on the number's 3CX webhook: the mailbox way (ntfy — an ntfy server
  is still needed for receiving) or the relay. On this route one request
  carries one recipient (a list is not read, so there is no group sending),
  a text without a picture is at most 160 characters, and with a picture at
  most 2048 characters were documented (326 measured, 2026-12-19); pictures
  travel inside the request. "Sent" means voip.ms took the message, not that
  it arrived; a refusal gives no reason (the app shows its own sentence), and
  a send with no answer is never repeated by itself.
- **L5, voip.ms group posts:** measured 2026-12-23 with one group message to
  three lines: each post from voip.ms names only the receiving number, so the
  app shows a group message as a private one-to-one message and cannot tell
  that it was a group message.
- **L3, voip.ms message list (`getMMS`):** a text over 160 characters is listed
  as MMS, and characters outside Latin-1 (`œ`, `ő`, emoji) are missing from the
  list. A text between two voip.ms numbers, with no phone involved, loses them
  too. The same text sent to the SIM arrived complete, so the loss is in the
  list, not in the message. A SIP line that reads its texts from this list would
  show them without those characters. Not checked: what the webhook delivers.
- **SIM side:** the app keeps pictures under the size Android reports for the
  carrier, never above 1,000,000 bytes. The carrier's real limit has not been
  measured ([MMS-CARRIER-LIMITS.md](MMS-CARRIER-LIMITS.md)).

## Records

- **R1, R2** (#41, 2026-12-22) and **R4** (#450, 2026-12-22): S25, build
  `1.1.9-dev+g4b96989e1`, one message each.
- **R3:** noted as known in the lab text matrix, 2026-12-20; repeat it with a record.
- **R5, R6:** `MMS-CARRIER-LIMITS.md` section 2, 2026-12-19.

- **R7** (#1015, 2026-12-23, 02:31 to 02:38 UTC): S25, trial build `7731156a5`
  (#929, #932, #933, #980 and #986 together), one message per case. SIP to SIM:
  seven texts sent by script from a voip.ms number; each was in the phone's
  message store once, character for character. Four of them were also seen in
  the app. SIM to SIP: two texts from the app's compose dialog; each was at
  voip.ms once and exact, with a successful delivery report.

- **R8** (#1015, 2026-12-23, 02:55 to 03:04 UTC): S25, one message per case. SIM
  to SIP with build `7731156a5`: 161 and 307 characters exact at voip.ms, once
  each; 167 characters with accents and emoji lost three characters in the list
  (L3), while the phone's own copy was exact. With a later trial build (local
  merge `fbaf39fda`, adds #954, #959, #950, #935, #1014 and #1018): 110
  characters with accents and emoji exact; one 190 kB picture shown as "Sent"
  and at voip.ms once. The bin asked before deleting a conversation, and Cancel
  deleted nothing.

## Rules for test sends

Send only through the lab's text guard and only to the owner's own numbers,
one message per case. Stop when it reports a limit. A long text arriving at
voip.ms is listed under MMS, not SMS: check both before calling it lost.
