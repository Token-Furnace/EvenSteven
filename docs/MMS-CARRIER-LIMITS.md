# MMS carrier limits — what the code does, what was observed, what is not known

Issue #450 (picture messages). Basis for code facts: main `eb130c60` (files under
`app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/` and
`feature-api/src/main/kotlin/org/evensteven/smsprovider/`); line references are to
that basis unless a statement says otherwise. **Recheck 2026-12-22:** the texting
fixes #899/#900/#903 have since merged (landed 20:12–20:20Z, present at main
`880db293`); statements they changed are updated below and marked with the new
basis. Fix scopes were per the PRs as boarded by cellular 2026-12-22 16:25Z, with
checker verdicts by issues-b (AGREE #899/#900 16:52Z, #903 18:00Z, delta AGREE
18:12Z) and review CLEAR-code conditionals stacked #899→#900→#903 (18:48Z).

Anything not listed under "Observed on a phone" is **NOT OBSERVED**. No carrier
limit in this document is guessed: where the carrier's real limit matters and was
never measured, it says so.

## 1. What the code does

### MMSC, proxy, auth, APN: entirely platform-delegated

The send/receive paths call `SmsManager.sendMultimediaMessage` /
`downloadMultimediaMessage` (`MmsLive.kt:47-59`, `:84-95`) and pass no MMSC URL,
proxy, port, credentials or APN. Carrier MMS settings (MMSC URL, proxy, port, auth, APN) are never read or
configured by our code — no `Telephony.Carriers` / `CarrierConfigManager` MMS-APN
access; the only carrier-config read in this path is the size value in §1 Size — and
there is no fallback selection logic: if `smsManagerFor` returns null, send/download
fails immediately (`MmsLive.kt:49-50`, `:91-93`).

Consequently the actual MMSC URL, proxy/port/auth handling, and APN type `mms`
requirements for any carrier are **NOT OBSERVED** and cannot be read from this
codebase. They are whatever Android/the carrier subscription provides.

### Size: device-side clamp over the carrier-config value

- Send reads `SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE`, defaulting to 300,000 bytes
  when absent, clamped to **[50,000 .. 1,000,000]** (`MmsLive.kt:50-51`).
- Images are shrunk to `cap - 20,000` (`MmsLive.kt:51-52`, `:61-68`): a JPEG
  already ≤ cap is sent unchanged at any dimensions (`:64`); otherwise decode,
  down-sample by powers of two until max dimension ≤ 1600px, then JPEG qualities
  `[85, 70, 50, 30]`, first result ≤ cap wins. `shrink()` returns null on **any**
  failure (decode or no quality fits), and the send then fails as
  `unreadable_picture`.
- Source read is bounded since #900: `MmsWire.readBounded(it,
  MAX_SOURCE_IMAGE_BYTES)` with `MAX_SOURCE_IMAGE_BYTES = 8,000,000`, returning
  null (→ `unreadable_picture`) when exceeded (`MmsWire.kt:21`, `:28`;
  `MmsLive.kt:69` at basis `880db293`). At `eb130c60` this read was unbounded
  `readBytes()` (`MmsLive.kt:62`); #900 also cleans shrink temp files on both
  paths.
- PDU codec hard ceilings (`MmsPduCodec.kt`): `MAX_PARSE_BYTES = 2 MiB`,
  `MAX_PARSE_PARTS = 200`; encode rejects non-positive or >2 MiB message budgets
  (`MmsPduCodec.kt:67-68`, `:224-226`). No caller in the attached live send path
  (`MmsLive`/`MmsWire`) references `MmsPduCodec`, so no attached code applies
  these caps on the live send; they bound the codec/proof side.
- Wire trim (`MmsWire.encoded()` trailing-zero trim) is bounded since #903:
  whole 16-bit-unit strip for UTF-16 charsets (never half a unit; malformed
  odd-length values left untrimmed — parity guard) and single-pass O(n)
  trailing-NUL strip for single-byte charsets (`MmsWire.kt` `encoded()`, basis
  `880db293`). At `eb130c60` it was an unbounded per-byte trim.
- Proof-runtime constants (proof flavor only, not production limits):
  `PROOF_MAX_PART_BYTES = 1,000,000`, `PROOF_MAX_MESSAGE_BYTES = 5,000,000`
  (defined `ProofMmsRuntime.kt:67-68`, used `:34-35`).

The carrier-enforced maximum for any specific carrier is **NOT OBSERVED**: code
shows only the device-side clamp over the platform-reported config value.

### Data path

Code performs no explicit mobile-data or APN-type check before sending; the
platform routes via `SmsManager`. Absence surfaces only after failure as carrier
error codes: `MMS_ERROR_NO_DATA_NETWORK (8)`, `MMS_ERROR_DATA_DISABLED (11)`,
`MMS_ERROR_INVALID_APN (2)` (`MmsCarrierErrorPolicy.kt:56-91`; live surfacing of
these codes is subject to the policy-caller qualifier in Retry below).

### Retry and duplicate-send behavior

The retry rules below are defined by the policy module
`MmsCarrierErrorPolicy`. **Whether the live send path invokes that policy is not
established in the attached code**: callers choose attempt count and bounds
(`MmsCarrierErrorPolicy.kt:139-141`; defaults overridable, `:247-251`,
`:304-308`), and no `MmsCarrierErrorPolicy`/`classify`/`shouldRetry` caller
exists in the attached `MmsLive.kt`, whose send is a single
`sendMultimediaMessage` call (`MmsLive.kt:57`) with a sent/failed result handler
(`:188-191`) and no retry loop. Policy-defined behavior:

- Defaults: **4 attempts total**, exponential backoff base 500 ms, cap 8 s
  (`MmsCarrierErrorPolicy.kt:95-104`). Within 4 attempts the delays actually
  taken are 500 ms, 1 s, 2 s (`shouldRetry` requires `failedAttempt <
  maxAttempts`, `:304-313`); `backoffMs(4)` = 4 s exists but is unreachable
  under the default maximum.
- Retryable MMS codes: 3 (unable to connect), 4 (HTTP failure), 5 (IO error),
  6 (retry), 8 (no data network). Terminal: 1, 2, 7, 9, 10, 11, 12. A valid
  HTTP error status overrides the MMS code: 3xx/408/425/429/5xx retryable;
  404/410/413/other 4xx terminal. For any valid HTTP error the **send** category
  is `SEND_FAILED` (`:170-171`, `:205-207`); HTTP 413 maps to
  `MESSAGE_TOO_LARGE` only as the **transfer** category (`:386-391`).
- **Uncertain sends with no usable HTTP status are never auto-resent.**
  Unknown/MMS-code-1 failures then map to `SENDER_UNCERTAIN`, which is not
  retryable (`:331-343`; retryable logic `:362-369`). Exception: code 1/unknown
  **with** a retryable HTTP status maps to `SEND_FAILED` and is retryable
  (KDoc `:30-34`; `classify` `:163-174`).
- Current honesty (since #899): `MmsWire.sendOutcome(ok, st)` maps
  `st == 0x80` → `ACCEPTED` (boxed SENT), `st < 0` (absent `-1` /
  unparseable `-2`) → `UNCONFIRMED` (boxed FAILED, never SENT), `!ok`/other →
  `FAILED` (`MmsWire.kt:160-166`; `MmsLive.kt:201-210` at basis `880db293`).
  At `eb130c60` the baseline was weaker: `ok && (st == 0x80 || st < 0)` counted
  absent/unparseable status as good and boxed the row SENT
  (`MmsLive.kt:189-190`).
- Download auto-retry is a separate policy for pending notifications:
  7-day window, minimum 5-minute monotonic interval, run at app start /
  history load (`MmsRetryPolicy.kt:7` KDoc; `MmsLive.kt:144`); a manual (tap)
  retry bypasses the interval but not the in-flight guard (`MmsLive.kt:87`,
  `:123-132`; constants `MmsRetryPolicy.kt:36-37`, selection `:61-82`,
  `:100-126`).

Whether a retry after `SENDER_UNCERTAIN` can duplicate on a live carrier network
is **NOT OBSERVED** (see packet leg 3), and whether the live path retries
per policy at all is not established above.

### Group MMS: what code supports

- The PDU codec supports plural recipients end to end: `SendReq.to`/`cc` are lists,
  encoding writes one `To` (0x97) header per recipient and one `Cc` (0x82) per Cc;
  decoding of `RetrieveConf` collects multiple `to`/`cc` into lists
  (`MmsPduCodec.kt:188-195`, `:249-256`, `:508-516`; fields `:151-156`).
  `NotificationInd` has no `to`/`cc` fields (`:109-123`).
- The send path accepts `List<String>` and encodes every recipient as
  `<number>/TYPE=PLMN` (`MmsLive.kt:47`, `:53-55`; `MmsWire.kt:17-22`), storing
  each address in the message row (`MmsLive.kt:221`).
- All recipients collapse into **one thread**:
  `Telephony.Threads.getOrCreateThreadId` over the full peer set
  (`MmsLive.kt:213-218`). SMIL layout is fixed (image + text regions), not
  recipient-aware (`MmsWire.kt:26-32`).
- Send is one `sendMultimediaMessage` call per message.

**Not known from code:** whether a carrier MMSC delivers one multi-recipient
transaction or fans out per recipient, and whether per-recipient delivery reports
are processed (flags exist in the codec; no per-recipient report handling was
found). Packet leg 4 cannot distinguish transaction-vs-fan-out from copy counts
alone (both yield one copy each); what it settles on current build is
delivery-to-each plus whatever per-recipient report behavior is observable. A
2026-12-19 throwaway group send already reached two recipients (§2) — leg 4
re-proves that on current build and records report behavior.

### Receive path (proof flavor gap)

`docs/SMS-ROLE-DUTIES.md` records the `WAP_PUSH_DELIVER` duty (persist complete MMS
before alert, recheck role) and states the proof receiver currently only
`inspect()`s the intent and returns — no decode, persistence, or alert path
(`SMS-ROLE-DUTIES.md:37`). Observed receives below were on
throwaway builds, not proof that the current proof/main receive path is complete.

## 2. Observed on a phone (recorded evidence)

Source: TEXTING TABLE boarded 2026-12-22 14:00Z by issues-b (audits A+B + seat
checks, no phones touched by the auditors), plus lane records cited there.
Throwaway/proof-build rows are **not** current-main proof. "Holder build" means
a build holding the default SMS role at the time. Size basis for the 864 kB rows
is as recorded in the source table (source-vs-wire size and cap in force not
recorded); under §1's clamp a byte-identical 864 kB send implies cap ≳ 884 kB
or the JPEG early-return — the rows stand as recorded outcomes, mechanism not
reconstructable from the record.

| When | Direction / kind | Result | Qualifier |
|---|---|---|---|
| 2026-12-18 | picture SEND small, SIM | PASS | holder build |
| 2026-12-19 | picture SEND, SIM, app-native | PASS, byte-identical at recipient; also at 864 kB | throwaway build |
| 2026-12-19 | picture RECEIVE small, SIM | PASS in-app, incl. 864 kB | throwaway build; formal current-main proof still owed |
| 2026-12-19 | group SEND, SIM, two numbers | PASS — both recipients got it | replies NOT DONE; build not recorded in source table |
| 2026-12-19 | voip.ms → SIM large picture | carrier loss/shrink (not app) | wire fact (build n/a) |
| 2026-12-19 | voip.ms MMS origination | sends **no SIP MESSAGE** for MMS (wire FAIL) | wire fact (build n/a) |
| 2026-12-21 | MMS picker-flow send; MMS+caption | PASS (Picture Sent; delivered bubble) | lane record; build not recorded in source table |
| 2026-12-21 | SENDTO attachment path | does not attach | lane record; build not recorded in source table |

Host-side script fixtures (attach-check, picker selection, guard refusal paths)
were verified on the desk (`450packet/FINDINGS.md`) — they are not phone evidence.

## 3. NOT OBSERVED

- Carrier MMSC URL / proxy / port / auth / APN values for any carrier.
- Carrier-enforced message-size maximum (only device clamp in §1 is known).
- Behavior at/above ~1 MB on current main (864 kB observed only on throwaway).
- Group **receive**; group replies; per-recipient delivery/read reports.
- Group transaction-vs-fan-out semantics and exactly-one-copy behavior on
  current build (see §1 Group).
- Formal current-main MMS **receive** proof at any size (only throwaway
  receives observed, §2).
- Retry-after-uncertain duplication behavior on a live network.
- Send-side MMSC oversize mechanism (413 vs truncate vs WSP reject) — inbound
  voip.ms→SIM shrink **was** observed (§2); the send-side mechanism was not.
- Carrier issuance of `Retry-After` — not observed; our code parses no such
  header and uses fixed backoff (established in §1, subject to the
  policy-caller qualifier there).
- MMS notification expiry enforcement before fetch.

## 4. Ordered S25 packet (one window, coordinator booking)

Executes inside an `s25-coord` booking under the coordinator standing orders
(silent order: Bluetooth/WAV only; guard rules unchanged: es-voipms queue only,
stop at limit — coordinator-boarded rules, not part of the packet records).
Scripts (lane packets, lead-patched 2026-12-22 after the Seat B dry-run; patch
evidence is the lead-side stub-harness re-run cited below, the attached packet
records predate the patches): `450packet/send-pictures-s25.sh` sha256
`670d24445169…` (supersedes checked `89615051…`; SUB thread-key now derived
from isub — was hardcoded `SUB=3`),
`4139packet/scripts/sms-single-out-s25.sh` sha256 `b6e37e148450…`,
`4139packet/scripts/sms-multipart-out-s25.sh` sha256 `7352c8432b0b…`.
`<LAB10>` is one allowlisted lab number (script-enforced allowlist, never
daily-driver numbers). Dry-run basis: stub-`adb`/`es-voipms` harness with
Samsung-shaped feeds (Seat B, originals then unpatched) — baseline and the
historical repeated-record isub shape pass on all scripts. The two SMS-leg
shape defects (multi-line isub records, spaced `availableServices`) are fixed
in the SMS scripts above and re-verified lead-side 2026-12-22 (stub run:
SIM-verify green on baseline/multi-line/tele-spaces feeds; live S25 SIM-verify
PASS subid=3/count=1 at 19:48Z with the distinct-id parser). Picker/attach
extreme shapes (zero-bounds items, dimensionless attach nodes) remain
fail-closed aborts; on those paths the abort is post-reserve with guard
result/verify surfaced, while SMS-leg shape aborts are pre-reserve (probe
only, no RID to surface). Nothing is sent on any abort.

| Leg | Command (in booking) | Pass rule | Guard cost | Minutes |
|---|---|---|---|---|
| 1 send image — EXISTING | `bash send-pictures-s25.sh 1pic <LAB10> 450packet` | exit 0; `GUARD_RESULT … verdict=sent`; attached-picture node ≥1 before Send tap; `category=sent` in logcat; recipient webhook copy count == 1 | probe 1 + reserve 1 + result 1 + verify 1 per attempt (exit 3 pre-Send only on: binary unresolvable, probe rc≠0, reserve rc≠0,
RID/text-file parse fail — refused-cleanup before exit 3 when an ID exists;
post-reserve aborts exit 5 after surfaced refused) | ~2–3 |
| 2 receive image — GAP | new `receive-image-s25.sh` (design: intent-open carrier thread, poll bubble + `content://mms` row count) | bubble present **and** exactly 1 inbound image row; timeout ⇒ UNKNOWN, never claim received | probe 1 only (receive sends nothing, no reserve — unless the extension reuses reserve for bookkeeping) | ~1–2 |
| 3 retry without duplicate — GAP wrapper | wrapper over leg 1 reusing UNKNOWN-never-resend: on uncertain, check recipient count first; resend only on proven zero copies under a **new** reserve | recipient count == 1 exactly; count == 2 ⇒ `ABORT DUPLICATE_TWO_COPIES`; blind resend is a policy violation | probe 1 + leg-1 cost per attempt | ~5–6 worst |
| 4 group — GAP | new `group-pictures-s25.sh` (extends leg-1 machinery, explicit group flag; single-recipient legs keep fail-closed group aborts) | every allowlisted chip resolved; all bubbles Delivered; webhook count == 1 **per recipient**; per-recipient report behavior recorded (observed or absent) | probe 1 + reserve/result/verify per attempt (per-recipient vs one group reservation unproven host-side — guard schema decides) | ~3–4 |

Legs 2–4 are designs, not yet scripts: they are the remaining packet work before
the window can run end-to-end. Leg 1 is ready with the patched sha above (SUB
derived — the hardcoded-`SUB=3` caveat in the pre-patch record is resolved;
picker swipe-retry and attach-desc fallback included and unit-verified
lead-side; full-flow picker shapes remain fail-closed).

## 5. Related fixes — landed, recheck done

#899 (honest unreadable send status — the former §1 `MmsLive.kt:189` SENT-boxing —
and per-part send reports), #900 (bounded shrink read + temp cleanup on both
paths — the former unbounded `readBytes()`), #903 (bounded single-pass wire trim
with parity guard — the §1 wire-trim bullet). All three merged 2026-12-22
(landed 20:12–20:20Z per merge lane). This section and the three statements above
were rechecked against main `880db293` in the follow-up revision; no other §1
statement changed under these fixes. Note the scope boundary: #899's per-part
reports concern SMS sender part outcomes, not MMS group delivery reports — the
§1 Group statement (no per-recipient report handling found) is unchanged.
