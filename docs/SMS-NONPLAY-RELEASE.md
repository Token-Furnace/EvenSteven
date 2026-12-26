# Non-Play SMS build — packaging plan (owner decision 2026-12-18)

> **SUPERSEDED by #1299 (2026-12-25):** carrier SIM texting is part of the
> NORMAL app now, one main, no flavor/switch. The Play build includes SIM
> texting; the `smsRoleProof` flavor, `-PsmsRoleProof=true` /
> `-PsmsProofShip=true` properties and the `+5/+6/+7` ship offsets are gone.
> Keep this file only as history of the non-Play-first plan.

Carrier SMS/MMS ships **first in a non-Play build** (GitHub / F-Droid
channels) at full default-SMS-app quality. The Play build stays SMS-free
and may only gain an SMS/Call-Log declaration after the non-Play build
has proven itself as Steve's daily SMS app on the S25. This document
defines that artifact. It changes no Play-facing configuration.

## What v1.2.0 needs for SIM texting

SIM texting stays in v1.2.0 (owner decision, 2026-12-22). The standard and
Play builds declare no SMS permission, so **they cannot send or receive SIM
texts**. v1.2.0 must publish the non-Play SMS APK defined below as well.

1. **Build:** `:app:assembleSmsRoleProofRelease` with `-PsmsRoleProof=true
   -PsmsProofShip=true -PabiSplits=true`. Leave the main manifest alone:
   `scripts/test_play_policy.py` and `scripts/check_sms_release_gate.py`
   fail if SMS permissions appear there.
2. **Permissions** (`app/src/main/AndroidManifest.xml`):
   `RECEIVE_SMS`, `READ_SMS`, `SEND_SMS`, `RECEIVE_MMS`, `RECEIVE_WAP_PUSH`
   (exactly these five; `WRITE_SMS` is not declared).
3. **Default SMS app:** Android grants the role only to an app that has all
   four entry points, and this manifest declares them: `SMS_DELIVER`,
   `WAP_PUSH_DELIVER`, `SENDTO` for `sms/smsto/mms/mmsto`, and
   `RESPOND_VIA_MESSAGE`. The user must accept Android's prompt. Without the
   role, SIM texting stays off; SIP texting still works.
4. **Google Play:** do not upload this APK. SMS permissions there need an
   approved Play Console declaration first (#696).

## Artifact definition

| Aspect | Value |
|---|---|
| Package | `org.evensteven.phone` — the main package. **Owner rule (2026-12-18): one EvenSteven app per phone.** Ship builds therefore drop the flavor's `.smsroleproof` applicationIdSuffix (debug proof builds keep it and must never be installed next to the main app). The non-Play build *replaces* the Play build on a given phone; the different signer (below) makes co-installation impossible anyway |
| Variant | `smsRoleProof` flavor × `release` build type, enabled only with `-PsmsRoleProof=true -PsmsProofShip=true` (see below) |
| Version | Same `versionCode`/`versionName` base as main (`1.1.9-dev`/12 at time of writing) with flavor `versionNameSuffix = "-smsproof"`; release-manager stamp appends `+<commit7>` exactly like lab builds |
| File name (GitHub release asset) | `evensteven-smsproof-<versionName>+<commit7>-<abi>.apk` per split (`arm64-v8a`, `armeabi-v7a`, `universal`). **Must build with `-PabiSplits=true`** like every published APK: the split versionCode scheme with **reserved SMS offsets** (`base*10+5/+6/+7` for universal/armeabi/arm64 in ship mode, per RELEASING.md §1 — any SMS artifact must upgrade any standard artifact of the same version under the one-app rule; e.g. SMS arm64 = 127 at base 12) is what already-installed builds carry — a universal-only build (no split scheme; base versionCode) is refused by Android as a downgrade. Lead ruling 2026-12-18 |
| CI candidate names | `app-smsRoleProof-<abi>-release-unsigned.apk` per split (+ universal) in artifact `evensteven-smsproof-<sha>` (unsigned evidence build, tags/dispatch only) |
| Signing | Release signing via the existing `keystore.properties` mechanism (`signingConfigs.release`, applied only when the file exists on the builder). **Ship asset must be signed on the lab builder (VM132-class) with the owner-held release keystore** — the same signer family as other lab builds. CI has no keystore and produces the unsigned candidate only; never publish the CI unsigned APK as the installable asset. Debug-variant proof builds (lab debug signer) remain dev/test builds only. |
| Minification | Release defaults (`isMinifyEnabled`/`isShrinkResources`, `proguard-rules.pro`) — identical to the Play release build |
| 16 KiB | Same preBuild native gate + bundle/APK verifiers as the standard release; CI runs `verify-bundle-splits.py` + `verify-16k-apk.py` on the SMS ship splits (tags/dispatch, issue #5) |

## Why `-PsmsProofShip` exists

Before this change the proof flavor's release variant was disabled
(`beforeVariants`: non-debug proof variants off), so only debug proof
builds could exist. `-PsmsProofShip=true` (requires
`-PsmsRoleProof=true`, enforced at configuration time) additionally
enables the release variant. Defaults are unchanged everywhere:

- No properties (Play build): no flavor, no SMS code/permissions. ✔ SMS-free by construction.
- `-PsmsRoleProof=true` only: flavor exists, debug variant only (as today).
- `-PsmsRoleProof=true -PsmsProofShip=true`: release variant enabled (this artifact).
- `-PsmsProofShip=true` alone: configuration fails with a pointer here.

In ship mode the flavor also drops its `.smsroleproof`
applicationIdSuffix so the artifact installs as the one allowed
EvenSteven package (`org.evensteven.phone`); debug proof builds keep
the suffix and are for emulator/lab use only, never sideloaded next
to the main app (owner rule, 2026-12-18).

## Build commands

CI candidate (tags `v*` or manual dispatch; unsigned):

```sh
gradle :app:assembleSmsRoleProofRelease -PsmsRoleProof=true -PsmsProofShip=true -PabiSplits=true --no-daemon --console=plain
```

Shippable asset (lab builder with `keystore.properties` present, same
command; the release signing config then applies automatically):

```sh
gradle :app:assembleSmsRoleProofRelease -PsmsRoleProof=true -PsmsProofShip=true -PabiSplits=true --no-daemon --console=plain
cp app/build/outputs/apk/smsRoleProof/release/*.apk ./   # per-ABI splits + universal, split versionCodes
# verify signer matches the lab release identity before publishing:
apksigner verify --print-certs evensteven-smsproof-*.apk
```

Upgrade path: same package + same signer upgrades in place; app-private
data (SMS proof DB) survives upgrades. Switching between the Play build
and this non-Play build on one phone requires uninstalling the other
first (different signer) — system SMS inbox rows written by either
build remain in the system provider until deleted there. Rollback =
uninstall this build and install the Play build.

## F-Droid interplay (issue #6 — do not break its gate)

The F-Droid recipe (`fdroid/org.evensteven.phone.yml`) sets **neither**
SMS property, so the F-Droid build remains the SMS-free main app and
every pin/count in `scripts/fdroid_checks.py` is unchanged (verified:
checker READY after this PR). Offering the SMS build *through* F-Droid
later means a recipe decision (add `-PsmsRoleProof=true
-PsmsProofShip=true` to its Gradle invocation + a scanner pass over the
flavor's sources) — explicitly **not** in this PR; the GitHub asset
above is the first non-Play channel.

## Ship gates (all must pass before the asset is published)

- [ ] **No false "sent" (#41, #803, #804):** #929, then #932 (saved reports
  for each part; one refused part makes the text failed) and #933 (texting
  relay status) merged. S25 proof still owed for a refused text and for a
  multi-part text with a failed part.
- [ ] **Texting matrix:** every OPEN and FAIL row of
  [TEXTING-MATRIX.md](TEXTING-MATRIX.md) is passed, or accepted by the owner
  and named in the release notes (#41, #42, #450, #747).
- [ ] **Composer (#973, #974):** #980 merged; Send stays visible above the
  keyboard and a picture waits for Send.
- [ ] **Deleting a conversation (#962):** #986 merged. Deleting a SIM
  conversation must work, or not be offered.
- [x] **#460 + #466 merged** (activation + live-derived `smsCapable`
  resolution).
- [ ] **#4 privacy:** the SMS section in `PRIVACY.md` and the in-app notice
  matches this build, and the hosted page is updated to the same text.
- [ ] **Device-sim L1–L4 PASS on the proof build** (role set, re-offer,
  receive, compose/send) on the S25, built from a main that includes
  #466 — earlier legs ran pre-#466 and L1 failed on component sync
  (fixed by #466); rerun owed. S25 must be replugged/unlocked first
  (device lane).
- [ ] **MMS stated honestly in the release notes:** one picture sent and one
  received passed on the S25 (#450, 2026-12-22). Group MMS, failed send,
  failed download and retry are not proven on a phone.
- [ ] 16 KiB verified on the exact ship splits: bundle-split and
  per-APK `verify-bundle-splits.py` / `verify-16k-apk.py` PASS_16K
  (arm64 + universal graded; armeabi zipalign-only, fail-closed
  ungraded) — CI step "Verify non-Play SMS ship splits (16 KiB)" on
  tags/dispatch, or the RELEASING.md checklist commands run locally.
- [ ] Signed asset verified: `apksigner verify --print-certs` signer
  matches the lab release identity; SHA-256 recorded; clean install +
  default-SMS role grant + one real send/receive round-trip on S25
  before announcing.

## Out of scope

Play flavor/declaration changes (none), F-Droid recipe SMS enablement,
and a separate SMS permission prompt: Android grants the SMS permissions
together with the default-SMS role.
