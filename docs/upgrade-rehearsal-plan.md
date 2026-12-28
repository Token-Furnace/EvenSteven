# Cross-track upgrade rehearsal and evidence plan

Status: **DRAFT for release-lead PR (issue #695, row B).** This file is a proposed
addition at `docs/upgrade-rehearsal-plan.md`. It was drafted from read-only
`main` at `ec1663975955cb0728b474a06a9e3b8d1b876ab2`; it changes no code, makes no
upload and is not pushed. The release lead opens the PR. No rehearsal has been
executed for this draft: every evidence row is `OWED`. Google Play production
submission is on hold (`PLAY-READINESS.md` header, `docs/RELEASING.md` related
docs); the Play-track rows below are the rehearsal and evidence plan for when
the tracks are usable, and the GitHub sideload baseline is the only channel
currently executable without Play Console.

Related: [`PLAY-READINESS.md`](../PLAY-READINESS.md) ("Before promotion"),
[`RELEASING.md`](RELEASING.md) §1 versionCode, §4 release checklist (in-place
upgrade on the S25 and S20), §8 recovery, §9 signing key safety, §10 F-Droid,
[`RELEASE-BUILD-LIST.md`](RELEASE-BUILD-LIST.md),
[`FDROID-RECIPE.md`](FDROID-RECIPE.md), `scripts/release-evidence.py` (machine-
readable signer fields from merged #1401), and
[`remote-api/device-check.md`](remote-api/device-check.md) for the redaction
precedent and lab device identities.

## 1. Gap and acceptance

The only written upgrade check today is the two-phone GitHub-APK install:
`docs/RELEASING.md` §4 installs over the previous release on the S25 and the
S20, requires `adb install -r` to succeed without `-d`, and makes one SIP and one
SIM call. There is no cross-track rehearsal or evidence plan for the Play
channel flow internal → closed → open → production.

Acceptance is the `PLAY-READINESS.md` "Before promotion" gate, applied **per
channel before promotion**:

- verify every Play-delivered base and split APK with
  `apksigner verify --print-certs`;
- match the app signing SHA-256 against the trusted release record and Play
  Console;
- test sequential upgrades with strictly increasing version codes and retained
  data;
- investigate and resolve any mismatch before promotion.

A green CI run or a passing release-evidence manifest alone cannot authorize
publication (`PLAY-READINESS.md` header). Missing evidence stays open; do not
backfill a PASS without a real run.

## 2. Channels and order

`channel` vocabulary and the rehearsal order. The four Play tracks are the
missing cross-track flow; `github-release` is the existing sideload baseline,
kept because it is the only channel runnable today and it already defines the
two-phone house check.

| channel | what it is | base build a rehearsal device starts from |
|---|---|---|
| `github-release` | signed GitHub release APK updated in place; the existing two-phone baseline | the previous published GitHub release split currently on the phone (or the lab phone's installed split code) |
| `play-internal` | Play internal testing track; internal testing does **not** count toward the closed-testing gate | the current internal-track build, or the GitHub base matching the prior published code for the first Play rehearsal |
| `play-closed` | Play closed testing track | the realistic prior code that closed testers / rehearsal devices currently have |
| `play-open` | Play open testing track | the production/open code currently on the rehearsal device |
| `play-production` | Play production | the current production version |

Flow: `github-release` baseline, then `play-internal → play-closed → play-open →
play-production`. Rehearse the build on the channel it is about to leave;
promote to the next channel only when that channel's evidence rows are PASS.

## 3. Inputs, prerequisites and privacy

- **Artifacts from the exact release commit/tag:** signed release splits built
  with `-PabiSplits=true` (version codes `B*10+0/1/2` for universal /
  `armeabi-v7a` / `arm64-v8a`; base `B` is 15 on `main` at this draft,
  `versionName` `1.1.9-dev`, application id `org.evensteven.phone`), the Play
  AAB, `SHA256SUMS`, and the CI release-evidence manifest
  (`release-evidence.json`). CI produces unsigned candidates only; the signed
  APKs/AAB and the keystore exist only in the private VM132 release environment
  (`docs/RELEASING.md` §4, §9). Drafting agents have no keys and no Play Console
  access.
- **Devices:** S25 (SM-S938W, active test mobile service) and S20 (SM-G781W, no
  SIM — upgrade, data and SIP-over-Wi-Fi verification only), per
  `docs/remote-api/device-check.md`. Test one installed build of the dialer
  family at a time on each device (`AGENTS.md`, one main / one build).
- **Test identities only:** a dedicated test SIP account/PBX with no external
  or PSTN dialing; a test SIM where a SIM call is made; no production subscriber
  account, no private network, no paid or emergency calls
  (`PLAY-READINESS.md` reviewer access).
- **Privacy / redaction:** evidence rows and the dated release record carry
  digests, counts and pass/fail only — no phone numbers, message or call
  content, account names or URIs, hostnames, tester identities or raw logs
  (`PLAY-READINESS.md`: keep private data, test accounts and signing material
  out of issues, CI, prompts and release records; record closed-testing
  engagement without tester identities). Raw logs and screenshots stay on lab
  hosts; follow the redaction precedent in `docs/remote-api/device-check.md`.
- **PERSON-ONLY — Steve (personal Play account):** Play Console track creation,
  AAB upload, track promotion, tester opt-in/roster, the production-access
  application, and reading the Play App Signing certificate from Console are
  Steve-only. Agents never auto-accept terms, certify compliance or change
  signing enrollment (`AGENTS.md`; `PLAY-READINESS.md`). Device/on-phone steps
  may be run by the named device lane; every Console action and
  Console-derived certificate value is Steve-only.

## 4. Generic rehearsal procedure (each channel, each device)

For an installed base build and a candidate target:

1. **Build / obtain the target.** The release lane builds the signed splits and
   AAB from the exact release commit and records artifact SHA-256s and the
   release-evidence manifest (`docs/RELEASING.md` §4). For Play tracks, Steve
   uploads the AAB to the target track (PERSON-ONLY).
2. **Install or confirm the base, then record it.** The rehearsal starts from
   a known base build: the previous GitHub release on the S25/S20, or the prior
   Play-track version. If a device is not already on that base, install the
   base APK in place (`adb install -r <base>.apk`; for a Play track, install the
   prior track version through Play) and confirm it launches with the baseline
   data. Do not uninstall to set the base — uninstalling loses data and makes
   the upgrade rehearsal invalid. Then record the installed code and base
   digest:
   - `adb shell dumpsys package org.evensteven.phone | grep -E "versionCode|versionName|lastUpdateTime"`
     (off-device alternative: `aapt2 dump badging <base.apk>`).
   - `sha256sum <base-apk-or-aab files>`.
3. **Note the retained-data baseline** as redacted counts/booleans only: number
   of lines/SIP accounts, message threads, call-history count, key settings
   (for example `sms_saved_senders_only`), and that the app opens. Do not open
   or export message, contact or account content.
4. **Upgrade in place.**
   - GitHub/sideload: `adb install -r <target>.apk` for the universal APK, or
     install the delivered base+split set together. It must succeed without
     `-d`. `INSTALL_FAILED_VERSION_DOWNGRADE` means the target code is not
     higher than the installed split code; `INSTALL_FAILED_UPDATE_INCOMPATIBLE`
     means a different signer (for example a lab or F-Droid key). Do not
     uninstall: uninstalling loses data and invalidates the rehearsal
     (`docs/RELEASING.md` §1, §4, §8).
   - Play tracks: Steve promotes or updates the track (PERSON-ONLY); on the
     device, update through Play and record the actually delivered version and
     its Play-delivered split APKs.
5. **Verify after upgrade.**
   - **versionCode strictly increased** over the base (and over the previous
     published release's split codes); record the after value. Codes only go
     up and are never reused; published APKs require `-PabiSplits=true`
     (`docs/RELEASING.md` §1).
   - **Retained data:** same line/account, message-thread and call-history
     counts; settings unchanged; app launches; the one-time legacy import did
     not duplicate (`evensteven_sip_accounts` preferences are imported once and
     left on disk; the encrypted `accounts.db` is preserved —
     `docs/DATA-FLOW.md`). Make one SIP test call; on a device with active test
     mobile service (S25) make one SIM test call. S20 has no SIM and verifies
     upgrade/data/SIP-over-Wi-Fi only. No emergency or paid calls.
   - **Signing identity:** run
     `apksigner verify --verbose --print-certs <file.apk>` on the base APK and
     on every Play-delivered base and split APK (one file per invocation).
     Record the `Signer #N certificate SHA-256 digest` value and the
     `Verified using v1/v2/v3 scheme ...: true` lines; the verify exit code must
     be 0. Match the digest to the trusted release record. For Play-delivered
     APKs, match the Play app signing certificate to Play Console and the
     record (Steve, PERSON-ONLY). Check the GitHub APK against that same
     identity before claiming cross-store compatibility; see §8 for the
     F-Droid caveat.
6. **Record the evidence row** (§6) immediately, redacted, with owner and date.
   The committed/release record carries the row and digests; private logs stay
   on the lab host.
7. **Promotion gate.** Any FAIL, an OWED device, a version code that did not
   increase, a signer mismatch, or observed data loss blocks promotion.
   Investigate per `PLAY-READINESS.md` "Before promotion" and
   `docs/RELEASING.md` §8; fix forward with a new version/code; never downgrade
   or uninstall to force a pass. Steve promotes Play tracks (PERSON-ONLY) only
   after the current channel's rows are PASS and the `PLAY-READINESS.md`
   before-promotion and closed-testing gates are met.

### Machine-readable evidence fields (merged #1401)

`scripts/release-evidence.py` (schema `evensteven.release-evidence/v1`) records,
per artifact in `release-evidence.json`:

- `artifacts[].sha256`, `artifacts[].size`, `artifacts[].abis_present`,
  `artifacts[].native_gate`;
- `artifacts[].signer.cert_sha256` — normalized APK signer certificate
  SHA-256 (lowercase hex, separators stripped); `signer.scheme_versions`
  (APK signature schemes verified), `signer.kind` (`distribution` when it
  matches `EVIDENCE_DISTRIBUTION_CERT_SHA256`, otherwise `test-signed`);
- for AABs, `artifacts[].signer.upload_cert_sha256` (#1401) and
  `signer.app_signing_cert_sha256`, which is intentionally `null`: the Play
  app-signing identity is not embedded in the bundle and must never be inferred
  from it. The app signing certificate is observed on Play-delivered APKs via
  `apksigner verify --print-certs` and read from Play Console by Steve.

Verify a manifest in the release environment with the upload/distribution pins
set:

```sh
python3 scripts/release-evidence.py verify <release-evidence.json> \
  --dist <dist-dir> --test-results <test-results-dir> \
  [--bundle-splits split-inventory.json]
```

`EVIDENCE_UPLOAD_CERT_SHA256` pins the expected AAB upload certificate and
`EVIDENCE_DISTRIBUTION_CERT_SHA256` the distribution APK certificate. The
manifest is CI/artifact evidence; the per-channel device row in §6 is the
human/device rehearsal evidence that CI cannot produce.

## 5. Per-channel notes

- **github-release (baseline, currently executable):** base is the last GitHub
  release split on the S25/S20; target is the signed release splits from the
  release commit; `adb install -r` without `-d`; existing two-phone check
  (`docs/RELEASING.md` §4). Build/VM132 and release-manager lanes own the
  artifacts; the S25/S20 device lane owns on-phone evidence; Steve approves and
  publishes the GitHub release. No Play Console action.
- **play-internal:** first Play track after Steve uploads the upload-key-signed
  AAB (PERSON-ONLY). Internal testing does not count toward the closed-testing
  12-tester/14-day gate. Rehearse install/update and the Play-delivered split
  `apksigner` identity on an opted-in rehearsal device.
- **play-closed:** Steve promotes internal → closed (PERSON-ONLY). Before
  promotion, record the closed-testing gate from `PLAY-READINESS.md`: at
  application time at least 12 testers remain opted in and each has been
  continuously opted in for the preceding 14 days; record engagement, feedback,
  changes and readiness evidence without tester identities. Rehearse the
  realistic prior-code → candidate upgrade on opted-in rehearsal devices.
- **play-open:** Steve promotes closed → open (PERSON-ONLY). Rehearse from the
  code open/production devices currently run; verify the delivered version on
  the open track.
- **play-production:** Steve applies for production access and records Google's
  decision; eligibility to apply, production access, release review and public
  availability are separate milestones (`PLAY-READINESS.md`). Before production
  promotion, every before-promotion row — all Play-delivered base/split
  `apksigner` checks, increasing version codes, retained-data upgrades — must be
  PASS. Verify the delivered version on the intended production track.

## 6. Evidence format

One row per (channel, device, base → target). Columns:

`channel | base sha256 | target sha256 | versionCode before → after | data checks | signer sha256 | pass/fail | owner | date`

- **channel:** one of §2; append `/ S25` or `/ S20` for the per-device row.
- **base / target sha256:** artifact digests (64-hex). For Play tracks use the
  Play-delivered base/split APK digests where available; otherwise the uploaded
  AAB/APK digest and note which.
- **versionCode before → after:** integer codes from `dumpsys`/`aapt2`; must
  strictly increase (split scheme `B*10+offset`).
- **data checks:** redacted summary only — line/account, thread and history
  counts equal before/after; settings unchanged; app launches; test call
  result; no uninstall and no `-d`. Example shape (not real data):
  `accounts 3→3; threads 12→12; history 40→40; sms_saved_senders_only unchanged; launch ok; SIP call ok; no -d`.
  Never put message content, numbers, names or URIs in the row.
- **signer sha256:** normalized lowercase hex from
  `apksigner verify --print-certs`, or manifest `signer.cert_sha256` for an APK
  / `signer.upload_cert_sha256` for an AAB upload. The Play app signing
  certificate is matched in Console by Steve (PERSON-ONLY).
- **pass/fail:** `PASS` only after a real run meeting every check; `FAIL` on any
  mismatch, data loss or install refusal; `OWED` means not yet run. Never
  pre-fill `PASS`.
- **owner:** named lane/person; Play Console actions are `PERSON-ONLY Steve`.
- **date:** ISO `YYYY-MM-DD`.

Pre-labeled template rows (all `OWED`; copy/add rows for the actual devices and
base→target hops; keep one row per channel-device-run). The S20 has no SIM: its
rows cover upgrade, retained data and SIP-over-Wi-Fi only.

| channel | base sha256 | target sha256 | versionCode before → after | data checks | signer sha256 | pass/fail | owner | date |
|---|---|---|---|---|---|---|---|---|
| github-release / S25 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data counts, settings, launch, SIP+SIM call, no -d>` | `<signer sha256>` | OWED | device lane S25; VM132/release-manager build; Steve publishes | `<YYYY-MM-DD>` |
| github-release / S20 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data counts, settings, launch, SIP/Wi-Fi, no -d; S20 no SIM>` | `<signer sha256>` | OWED | device lane S20; VM132/release-manager build; Steve publishes | `<YYYY-MM-DD>` |
| play-internal / S25 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; split apksigner>` | `<app/upload signer sha256>` | OWED | device lane S25; Play upload/promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-internal / S20 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; S20 no SIM>` | `<app/upload signer sha256>` | OWED | device lane S20; Play upload/promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-closed / S25 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; split apksigner>` | `<app/upload signer sha256>` | OWED | device lane S25; Play promotion + 12/14 gate PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-closed / S20 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; S20 no SIM>` | `<app/upload signer sha256>` | OWED | device lane S20; Play promotion + 12/14 gate PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-open / S25 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; split apksigner>` | `<app/upload signer sha256>` | OWED | device lane S25; Play promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-open / S20 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; S20 no SIM>` | `<app/upload signer sha256>` | OWED | device lane S20; Play promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-production / S25 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; split apksigner>` | `<app/upload signer sha256>` | OWED | device lane S25; production decision/promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |
| play-production / S20 | `<base sha256>` | `<target sha256>` | `<vc before> → <vc after>` | `<redacted retained-data checks; Play update; S20 no SIM>` | `<app/upload signer sha256>` | OWED | device lane S20; production decision/promotion PERSON-ONLY Steve | `<YYYY-MM-DD>` |

Keep the dated release record outside the source tree
(`PLAY-READINESS.md`, "Before any Play upload"). This table is the format and
the blank template; filled records are release records and are not committed.
If a channel/device combination cannot be scheduled, leave the row `OWED` with
the reason in the release record; never mark it PASS.

## 7. Owners and lanes

| channel | build / artifacts | on-device rehearsal | Console / promotion |
|---|---|---|---|
| github-release | VM132 build lane + release-manager lane; signed splits, `SHA256SUMS`, evidence manifest | S25/S20 device lane; `adb install -r`, data/call evidence | none; Steve approves and publishes the GitHub release |
| play-internal | release lane; upload-key-signed AAB + evidence | device lane S25/S20 on the internal track | **PERSON-ONLY Steve**: upload, track, opt-in |
| play-closed | release lane; AAB + evidence | device lane S25/S20 where opted in; closed-test gate evidence (no tester identities) | **PERSON-ONLY Steve**: promotion, tester roster, gate |
| play-open | release lane; AAB + evidence | device lane S25/S20 on the open track | **PERSON-ONLY Steve**: promotion |
| play-production | release lane; AAB + evidence | device lane S25/S20; before-promotion rows all PASS | **PERSON-ONLY Steve**: production-access application, Google decision, promotion |

Cross-cutting: the release manager is Steve or the lane Steve names in the
release issue (`docs/RELEASING.md` §4); the merge-coordinator lane owns the
release PR and green required CI; the VM132/build lane owns signed artifacts in
the private release environment. Steve owns release approval, publishing, the
release keys and all Play Console tracks. Agents have no keys or Console access
and do not auto-accept terms or change signing enrollment (`AGENTS.md`).

## 8. Other stores and non-goals

F-Droid signs with its own key unless and until reproducible builds ship our
signature (`docs/RELEASING.md` §9, §10; the F-Droid recipe rehearsal in
`docs/FDROID-RECIPE.md` is still disabled). Today an F-Droid build is a separate
install: moving between F-Droid's key and the release key fails with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE` and requires an uninstall
(`docs/RELEASING.md` §8). Record the F-Droid signer separately. The
`PLAY-READINESS.md` same-identity check against "reproducible F-Droid APKs"
applies only if F-Droid ships our signature; do not claim an identity match or
cross-store compatibility before that. This plan adds no build variant, flavor,
version code or signing change; it records the existing one-build /
one-developer-identity process. Play remains on hold: this draft performs no
upload, promotion or release.

## 9. Open items

- All ten evidence rows are `OWED`: no build, install, upgrade, `apksigner` or
  device run was executed for this draft (the drafting container has no usable
  Android SDK/device; Play is on hold). Actual rehearsal needs the android/device
  seat, VM132 signed release artifacts and Steve's Play Console/keys for the
  Play tracks.
- The first Play internal rehearsal additionally needs Play account/app setup
  and an opted-in rehearsal device; the closed track needs the 12-tester /
  14-day gate and production needs the production-access decision.
- Release lead: open the PR adding this file at `docs/upgrade-rehearsal-plan.md`,
  align lane names with the actual release issue, and fill evidence rows only
  from real runs.
