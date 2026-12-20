# Non-Play SMS build — packaging plan (owner decision 2026-12-18)

Carrier SMS/MMS ships **first in a non-Play build** (GitHub / F-Droid
channels) at full default-SMS-app quality. The Play build stays SMS-free
and may only gain an SMS/Call-Log declaration after the non-Play build
has proven itself as Steve's daily SMS app on the S25. This document
defines that artifact. It changes no Play-facing configuration.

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

- [ ] **#41 late-delivery fix landed** (carrier SENT/DELIVERED reports
  reconciled idempotently; timeout→delivered-with-late-flag, duplicates
  no-op) — cellular lane, claimed; gate for any release.
- [ ] **#460 + #466 merged** (activation + live-derived `smsCapable`
  resolution) — both merged (update at cut time).
- [ ] **#4 privacy SMS section merged** (PR #468: conditional SMS
  coverage in `PRIVACY.md` + in-app notice, de-drafted per owner
  decision) and the hosted page updated to match.
- [ ] **Device-sim L1–L4 PASS on the proof build** (role set, re-offer,
  receive, compose/send) on the S25, built from a main that includes
  #466 — earlier legs ran pre-#466 and L1 failed on component sync
  (fixed by #466); rerun owed. S25 must be replugged/unlocked first
  (device lane).
- [ ] **MMS status stated honestly in the release notes**: receive =
  descriptor-logged only; no MMS compose/display wiring
  (`MessagesTab` has no MMS path today — #42 AC2 partial). The release
  must not claim MMS support it does not have.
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
MMS media handling, SMS runtime-permission request flow (none exists
in source today — declared permissions are checked, granting path is
an open device-proof item under #41/#42).
