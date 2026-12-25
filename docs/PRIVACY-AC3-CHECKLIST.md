# Privacy AC3 cross-check checklist (issue #4)

Owner decision 2026-12-18: the public policy at
<https://www.aitokenfurnace.com/projects/evensteven/privacy/> is the source
of truth; `PRIVACY.md` and the in-app notice (`docs/PRIVACY-NOTICE-DRAFT.md`
≡ `app/src/main/res/raw/privacy_notice.txt`) mirror it. This checklist is
the AC3 record: compare the policy against a clean install and each optional
feature, and record discrepancies for the Play Data safety form.

**Executor:** device lane (clean installs + role grants need handsets).
**Verifier:** release lane (checks returned evidence against the notice;
closes #4 only when every row is recorded, with a different-model check).

## Cells (one row per build × feature state)

| # | Build (commit/sha + variant) | State | Observed (evidence file) | Matches notice? | Data-safety discrepancy to record |
|---|---|---|---|---|---|
| 1 | | Clean install, no accounts, no permissions granted. **Also open Settings → Privacy policy**: compare dialog text with `docs/PRIVACY-NOTICE-DRAFT.md` + public page; tap Open, record browser URL | | | |
| 2 | | Default phone role granted, no SIP account | | | |
| 3 | | SIP account added (local PBX test account), registration on/off; **STUN sub-run**: repeat with a public-domain account (Tailscale off) and capture `stun.zadarma.com` traffic; **reboot sub-step**: auto-start-on-boot reconnect (default on) | | | |
| 4 | | Embedded Tailscale ON (hosted control plane) | | | |
| 5 | | Embedded Tailscale ON (self-hosted/Headscale-style URL) | | | |
| 6 | | Push ON — UnifiedPush distributor; **RFC 8599 sub-step**: toggle ON (default off), capture REGISTER Contact `pn-provider=unifiedpush;pn-prid=…` at PBX, toggle OFF and confirm absent | | | |
| 7 | | Push ON — direct ntfy (default `ntfy.sh` and custom server) | | | |
| 8 | | SOCKS5 proxy configured on an account — **observation only**: record whether SIP traffic actually traverses/clamps/is dropped (engine behaviour UNKNOWN U11); do not assert relayed. (Embedded-Tailscale loopback relay belongs to cells 4/5: capture `127.0.0.1:<port>` sockets + `[tsnet] SIP relay …` log lines, loopback-only plaintext hop) | | | |
| 9 | | TURN/relay-only policy selected (expect refusal: account ERROR `relay-only media unavailable`, removed, no TURN/SIP traffic; RELAY_PREFERRED is advisory — record separately if exercised) | | | |
| 10 | | Call-screening role granted; rules on (saved/unsaved/blocked/withheld) | | | |
| 11 | | Recording consent ON (`recording_consent_enabled=true`) + explicit tap during a SIP call. Artifacts (debuggable build/root only): `filesDir/recordings/rec-<callId>-<ts>.wav` (+`.partial.wav` while recording), stop on hold/call-end/permission-loss/merge, in-call delete removes file; release build: record limitation | | | |
| 12 | `smsRoleProof` build, default-SMS role granted (`-PsmsRoleProof=true`; ship installs as main package, debug keeps `.smsroleproof`). Precheck runtime SMS grants (`dumpsys package`). Capture: log tag `SmsRoleProof`, DB `sms-delivery-proof-v1.db` row, system `Sms.Inbox` READ=0 row, notification channel `sms_saved_proof` (VISIBILITY_SECRET, saved-senders-only in proof), multipart reassembly, sent via selected subscription (no Sent copy), MMS descriptor-only log line (no DB/inbox row) | | | |
| 13 | Release build (no proof flavour) | Confirm via `aapt dump permissions`/merger report: no SMS/MMS/WAP permissions, no proof components, SMS banner absent/`UNAVAILABLE`; FirebaseMessaging removal + no GMS deps in merged manifest | | | |
| 14 | | VoIP messages: send + receive SIP MESSAGE; verify `evensteven_voip_messages.db` rows, notification (sender+body), delete message/thread, account removal keeps history | | | |
| 15 | | Leak surfaces: copy SIP log / push endpoint / message body / contact number → clipboard contents captured then cleared; lock-screen notification + showWhenLocked in-call screen screenshots (public vs secret visibility per surface) | | | |
| 16 | | Camera/video call (permission prompt, media to peer) + Bluetooth headset route (playback+capture device selection) | | | |
| 17 | | System Tailscale app present/connected: app detects it (`<queries>`), `100.64.0.0/10`/`*.ts.net` disables STUN, Open launches the other app | | | |
| 18 | Live captions (`-PnpuCaptions=<folder> -PlinphoneTapNative`): consent, model download (expect only the pinned model archive hosts), one SIP call, transcript kept, deleted with the call record; remote-control session reading captions (`events.poll`). Saved call audio: EvenSteven does not save call audio for a later write-up; audio saved by an older version is deleted when the new version first starts | | | |

## Per-cell checks

- Permissions actually requested vs the notice's rationale paragraph.
- Anything leaving the device (destinations observed: SIP server, STUN,
  ntfy/distributor, Tailscale control plane, carrier for SMS/cellular) vs
  "What's sent where".
- New local stores/files vs "What's stored locally" (+ `docs/DATA-FLOW.md` §3);
  record `feature_state` keys/values after each feature enable (U14 — record
  observed content, do not assume emptiness).
- Evidence variant: prefs/DB/file inspection needs a debuggable build
  (`run-as`); merged-manifest/UI evidence needs the release build. Record
  which variant each row used. SIP-engine logcat is debug-only — on release
  builds use the in-app SIP log panel instead.
- Capture method per row (device dumpsys/provider query, PBX/server logs, or
  network capture) — app logs alone are secondary evidence.
- Deletion paths named in the notice actually work (Clear SIP, message
  delete, account removal leaving history, clear-storage effect).
- If the public page and repo texts diverge (e.g. hosted page not yet
  updated with SMS/screening/recording sections), record it here — the
  hosted page is the source of truth and must be updated to match
  `PRIVACY.md` before the listing relies on it.

## Sign-off

- Device executor + date:
- Release verifier + date:
- Discrepancies carried to the Play Data safety form (list):
