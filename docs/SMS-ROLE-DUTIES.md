# SMS role duties — before ever enabling the SMS role

> **DOCUMENTATION ONLY — no behavior change, no role request path added.**
> This file records what a future default-SMS enablement would have to prove.
> It does not enable anything: the release build still declares no SMS
> permissions or components (see §1). The pure eligibility snapshot in
> `feature-api` is consumed by the proof flavour's snapshot gate only
> (§5); nothing in the release build consumes it.

> **SUPERSEDED by #1299 (2026-12-25):** carrier SIM texting is part of the
> normal app now; the release build declares the role-eligible SMS
> permissions/components and the proof flavour is gone. §1's "release
> disabled status quo" rows are historical; the duties rows still apply.

> **Historical (noted 2026-12-22).** The "as-is" columns below describe the
> first proof. The `smsRoleProof` build now requests the role, sends SIM texts,
> stores and shows MMS, and sends "Reply with a text" replies. For what ships,
> see [SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md). The standard build
> still has no SMS access.

Every row below cites `file:line` in the tree this document was written
against. "Duty" means what the platform expects of the default SMS app;
"as-is" means what the current (proof-only) code actually does.

## 1. Release-disabled status quo (must stay true until duties are met)

| Fact | Evidence |
|---|---|
| Main manifest declares phone/call-log permissions only; no `*_SMS`/`*_MMS`/`*_WAP_PUSH` permission | `app/src/main/AndroidManifest.xml:19-25` |
| That absence is guarded by a source test: any permission ending `_SMS`, `_MMS` or `_WAP_PUSH` in the main manifest fails | `scripts/test_play_policy.py:19-25` |
| Play posture: "Keep SIM SMS out until default SMS duties, role checks, and permission declarations are verified" | `PLAY-READINESS.md:12-16` |
| The SMS proof is opt-in: `-PsmsRoleProof=true` only, default false | `app/build.gradle.kts:20` |
| Opt-in flavour adds the `.smsroleproof` applicationId suffix | `app/build.gradle.kts:121-129` |
| Only the proof flavour links `:sms-inbound`, `:sms-persistence`, `:sms-provider` | `app/build.gradle.kts:169-173` |
| Non-debug proof variants are disabled | `app/build.gradle.kts:198-202` |
| Proof components are all `enabled=false`, `exported=false`, with no intent-filters: "Private, disabled components and no role intent filters" | `app/src/smsRoleProof/AndroidManifest.xml:3-28` |
| There is no outgoing carrier SMS path at all today (no `SmsManager`/`sendTextMessage` in the tree; SIP sending is a separate account-based transport) | Tree grep, no matches; contrast `app/src/main/java/org/evensteven/phone/ui/messages/MessagesState.kt:146,182-186` is SIP registration state, not carrier eligibility |
| There is no production SMS role-request flow: the generic `RoleGateway` (`isRoleAvailable`/`isRoleHeld`/`createRequestIntent`) has no Android implementation, only test fakes | `feature-api/src/main/kotlin/org/evensteven/phone/screening/RoleGateway.kt:3-13` |

Existing users therefore default to **no carrier SMS access by absence**,
not by a modeled setting. Nothing in this document changes that.

## 2. Required entry points (default-SMS duties) vs proof shape today

| Duty (required before enabling) | Proof shape as-is | Evidence |
|---|---|---|
| **SMS delivery — `SMS_DELIVER`.** A receiver for `Telephony.Sms.Intents.SMS_DELIVER_ACTION` must durably persist the complete message **before** any alert is posted, and must recheck role hold at entry and before handoff (TOCTOU). | The proof receiver matches the SMS intent, gates on the role, then runs durable intake on a worker (`goAsync` + `durable = true`) whose completion is handed to delivery. Durable delivery saves to the local store before the provider insert, acknowledges, and only then may alert; on role loss the alert is suppressed. Role is rechecked repeatedly inside intake and delivery. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt:27`; `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsCompleteMessageIntake.kt:50-59,89,107,114,162-175`; `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/DurableSmsDelivery.kt:104-105,114-117,127-137,139-149,152-155`; `app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidInboundSmsAdapter.kt:17-21,39-40,260-266` |
| **MMS delivery — `WAP_PUSH_DELIVER`.** A receiver for `Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION` with type `application/vnd.wap.mms-message` is the MMS entry point; it owes the same persist-before-alert and role-recheck duties as SMS. | The proof declares an MMS receiver and the matching action/type, but it only `inspect()`s the intent and returns — no MMS decode, persistence, or alert path exists in the proof. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt:28,57-61`; `app/src/smsRoleProof/AndroidManifest.xml:11-15` |
| **Compose — `ACTION_SENDTO`.** An exported activity handling `Intent.ACTION_SENDTO` with a messaging scheme (`sms`/`smsto`/`mms`/`mmsto`) opens a fresh compose UI; it must not treat the incoming intent as already-handled mail. | The proof activity matches `ACTION_SENDTO` + messaging scheme, `inspect()`s, then immediately `finish()`. It proves entry shape only. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt:29,32-35,48,63-69`; `app/src/smsRoleProof/AndroidManifest.xml:17-22` |
| **Respond-via-message — `ACTION_RESPOND_VIA_MESSAGE`.** The declared service must actually send the message the platform hands it (or properly decline); silently dropping the intent fails the duty. | **As-is this would silently fail if ever enabled:** the proof service returns `onBind(...) = null`, only `inspect()`s the intent in `onStartCommand`, then `stopSelf(...)` with `START_NOT_STICKY`. It sends nothing. Do not enable this service without replacing that body. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt:30,71-79`; `app/src/smsRoleProof/AndroidManifest.xml:24-28` |
| Entry-shape proof result authorizes nothing: a held role only yields `UNIMPLEMENTED`, a missing role `ROLE_REQUIRED`, a wrong intent `WRONG_INTENT`; exceptions while checking the role collapse to `false` (not-held). | Stated in code: "This flavor proves entry shape only. No result authorizes handling a payload." The `try/catch (RuntimeException) -> false` collapse is one of the gaps the pure eligibility predicate is meant to supersede (adapter-side, deferred). | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt:15-20,37-45` |
| Provider writes are role-gated at the adapter: insert/query/markRead recheck the role and surface `SecurityException("SMS role not held")`; an explicit subscription must be present (negative or `DEFAULT_SUBSCRIPTION_ID` is refused). | Implemented in the proof adapter; the platform grants provider access to the default SMS app itself, so no manifest permission is declared for the provider surface. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsProviderGateway.kt:19-21,32-34,106-114` |
| Role loss mid-intake is detected passively by TOCTOU rechecks and pending state is cleared, but attribution is silent: the receiver returns/swallows failures with no category logged. | `clearPending()` discards pending assembly and returns `RoleLost`; the receiver's `catch (RuntimeException)` comment claims "No claimed outcome or retry after an unknown write" and records nothing further. Category-only logging at the receiver catch, the rejected-execution branch and the alert-post catch landed in the v1.2.0 J4 no-silent-failure pass (`RECEIVER_EXCEPTION`/`RECEIVER_REJECTED`/`ALERT_FAILED` category lines, exception class only); the silent-attribution gap for the remaining return paths above stays as documented. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsCompleteMessageIntake.kt:127-130,168-169,176-178`; `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/DurableSmsDelivery.kt:158-162` |

## 3. Permission review list (required before exposing a role request)

Each permission below must be explicitly reviewed — declared or consciously
omitted with a recorded reason — before any SMS role request is exposed.
Today **none** of the runtime SMS permissions is declared or requested
anywhere, and the release manifest guard (§1) forbids adding the SMS/MMS
suffixes casually.

| Permission | Review point | Evidence today |
|---|---|---|
| `android.permission.READ_SMS` | Needed to read the provider inbox the default app owns; decide declared-vs-role-granted before enabling. | Not declared in main manifest (`app/src/main/AndroidManifest.xml:19-25`); blocked in release by `scripts/test_play_policy.py:23-25`; not declared in the proof manifest either (`app/src/smsRoleProof/AndroidManifest.xml:1-30` has no `<uses-permission>`). |
| `android.permission.RECEIVE_SMS` | Needed for the `SMS_DELIVER` path outside the default-role grant; review against the receiver design in §2. | Same evidence as `READ_SMS` above. |
| `android.permission.SEND_SMS` | Needed for any outgoing carrier SMS; there is no send path today (§1), so this is a new-surface decision, not a checkbox. | Same evidence as `READ_SMS` above; no `SmsManager` send in tree. |
| `android.permission.WRITE_SMS` | Not declared (dropped after the emulator proof: default-app role grants provider access; without the role provider writes are refused by the role gates). | Role-grants-provider-access rationale at `app/src/main/java/org/evensteven/phone/sms/AndroidSmsProviderGateway.kt:19-21`; WRITE_SMS field removed at API 23, minSdk 26. |
| `android.permission.BROADCAST_SMS` | Sender guard (`android:permission`) for the SMS delivery receiver, so only the platform can deliver to it. | Proof manifest component guard: `app/src/smsRoleProof/AndroidManifest.xml:5-9`. |
| `android.permission.BROADCAST_WAP_PUSH` | Sender guard for the MMS (`WAP_PUSH_DELIVER`) receiver. | Proof manifest component guard: `app/src/smsRoleProof/AndroidManifest.xml:11-15`. |
| `android.permission.SEND_RESPOND_VIA_MESSAGE` | Sender guard for the respond-via-message service. | Proof manifest component guard: `app/src/smsRoleProof/AndroidManifest.xml:24-28`. |
| `android.permission.READ_CONTACTS` (already held for dialer) | Alert-path contact naming rechecks this at post time; orthogonal to SMS eligibility and must not be conflated with it. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt:90-94,107-110`; `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsCompleteMessageIntake.kt:187-200` |
| `android.permission.POST_NOTIFICATIONS` (API 33+) | Alert posting is separately permission-checked; also orthogonal to SMS eligibility. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt:91-94` |

Note the distinction the manifest makes today: the proof manifest's three
`android:permission` attributes above are **component sender guards**, not
`<uses-permission>` declarations — the proof requests no runtime SMS
permission at all.

## 4. SDK / role-API note (API 33 floor)

| Fact | Evidence |
|---|---|
| `minSdk = 33` (#851 no-back-compat), the S20 FE's level: every supported device has the full API 29+ role model. | `app/build.gradle.kts:247` |
| `RoleManager` (and `ROLE_SMS` request/availability APIs) exists on API 29+, so it is always available at this floor. The generic pure contract is implemented over RoleManager. | `feature-api/src/main/kotlin/org/evensteven/phone/screening/RoleGateway.kt:3-13` |
| The proof gate answers `isSmsRoleHeld()` from a RoleManager snapshot; the pre-29 `Telephony.Sms.getDefaultSmsPackage` fallback is gone with the floor. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/AndroidSmsProviderGateway.kt:26-31` |
| The eligibility snapshot's `roleSupported` is `true` unconditionally; `roleAvailable`/`roleHeld` still come from RoleManager and are decided explicitly rather than silently defaulted. | `app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsRoleSnapshotProducer.kt:38-54` |

## 5. Eligibility model (pure; consumed by the proof gate only, not release)

`feature-api/src/main/kotlin/org/evensteven/smsprovider/SmsEligibility.kt`
adds a pure, Android-free snapshot + predicate staging the five issue #38
states (`UNAVAILABLE`, `NOT_HELD`, `MISSING_PERMISSION`, `READY`, `REVOKED`).
The snapshot half is now consumed in the proof flavour only:
`AndroidSmsRoleSnapshotProducer` (proof-only `RoleManager` observation,
§4) builds `SmsRoleSnapshot` via `smsRoleSnapshotOf`, and
`SnapshotSmsRoleGate` adapts it back to the existing boolean `SmsRoleGate`
(`feature-api/src/main/kotlin/org/evensteven/smsprovider/SmsProviderContracts.kt:23-26`,
unchanged) by reading `roleHeld`/`observationFailed` directly
(`app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsRoleSnapshotProducer.kt:34-71,94-99`).
The `eligibilityOf` predicate itself still has no production caller — only
its tests exercise it — so release behavior is identical: no release
caller, no manifest or permission is touched, and no role request exists.
Exceptions are deliberately not modeled by the predicate — collapsing a
platform failure into a snapshot is the producer's job. Per-operation
readiness (receive vs provider-write vs send) is likewise not modeled
yet (§3).

Inbound alert preference (issue #39): `decideInboundAlert`
(`sms-inbound/src/main/kotlin/org/evensteven/smsinbound/InboundAlertPolicy.kt`)
is the single alert-decision source. Its semantics are explicit:
`ALL` alerts regardless of contact outcome; `SAVED_SENDERS_ONLY` alerts
only a resolved saved contact. `LOOKUP_FAILED` (timeout, revoked
contacts access, lookup exception) never counts as saved — under `ALL`
it alerts because the mode is `ALL`, not because failure counts as
saved. `RoleGatedSmsProvider` takes this mode as a constructor parameter
(default `ALL`) and applies the same function at delivery and at
notification-retry; the proof constructions (`SmsCompleteMessageIntake`
shared instance, `DurableSmsDelivery` via `AndroidSmsDeliveryRuntime`)
pass `SAVED_SENDERS_ONLY` explicitly to preserve the proof demo's
saved-only alerting, which was `ALL`'s effective behavior before the
semantics fix. Pure `CarrierInboundIntake`
(`sms-inbound/src/main/kotlin/org/evensteven/smsinbound/CarrierInboundIntake.kt`)
orchestrates assembly → durable unread store → alert decision → notify
and reports row/alert/unread counts separately. The persisted boolean
preference `sms_saved_senders_only` (default `false` = `ALL`) lives in
`SettingsRepository`/`SettingsSnapshotMapper`/`SettingsValueEncoder`
with no release runtime consumer; its wiring point is the proof/pure
intake constructors' `alertMode` parameter via
`inboundAlertMode(savedSendersOnly)`.

Deferred follow-ups, in order, none of which this document performs:

1. Adopt `eligibilityOf` in a production caller (per-operation readiness,
   including the pre-29 `roleSupported` decision in §4).
2. Category-only role-loss attribution logging at the remaining silent
   receiver sites cited in §2.
3. UI gating and any role-request flow — a maintainer decision, last.
