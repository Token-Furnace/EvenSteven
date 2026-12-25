# Release build list (task g, 2026-12-19)

What the next milestone build must contain, artifact by artifact, with the
two account fixes as explicit gates. Companion docs: `RELEASING.md`
(process), `FEATURE-MATRIX.md` (variants), `SMS-NONPLAY-RELEASE.md`
(non-Play SMS asset), `FDROID-RECIPE.md` (F-Droid, still disabled).

## Account-fix gates (both must land before this build is cut)

### F1 — store: one bad account row must never wipe the others — **BLOCKING, open**

- Tracker: issue #591 (open; emulator repro: corrupt one of four rows →
  load empty → next save persists only the new row).
- State on main (audited `71ec6226`): **absent**. `SipAccountRecords`
  (`data/.../SipAccountRecords.kt:19-38`) maps every row eagerly —
  `readAccount` throws on missing/non-string `id`/`username`/
  `password`/`domain`, aborting all rows; `SipAccountRepository`
  (`app/.../SipAccountRepository.kt:122-130`) catches everything and
  returns `decode("[]")`, and decrypt failure also collapses to `"[]"`
  (fresh-install semantics). The next save/delete then permanently
  overwrites the encrypted blob with the surviving subset.
- Required fix shape (from audit): per-row tolerant decode keeping raw
  rows paired with parsed accounts (pairing must stay correct in
  `save`/`delete`); undecryptable/unparseable store must refuse writes
  (visible error, ciphertext untouched) instead of masquerading as
  empty; atomic `commit()`; category-only logging; regression tests
  (mixed good+bad rows survive round-trip, malformed blob + save
  refused byte-identical, Keystore failure case).
- Owner: intellect/sip-net lane per #593 note; **no PR exists yet**.

### F2 — delete question: confirm before deleting a line — **satisfied by merge**

- PR #593 merged (`d2916ea1`): trash tap now opens a confirmation dialog
  naming the line (`SettingsLinesSections.kt:291,309-319`), Cancel is
  the safe default, only explicit Delete confirms; host guard + Compose
  tests + 19-locale strings included. This build list requires that
  merge (or equivalent) to be in the release commit — verify with
  `git merge-base --is-ancestor <593-merge> <release-commit>`.

## Artifacts

VersionCode scheme for published builds: `-PabiSplits=true` is
mandatory (split codes `B*10+0/1/2` = universal/armeabi/arm64; a
base-only universal build cannot upgrade an installed split build).
CI's standard leg builds without `abiSplits` (base code) — the signed
lab build must add the flag (see SMS doc precedent).

| # | Artifact | Build command additions | Signing | Gate |
|---|---|---|---|---|
| 1 | Main APK splits (universal/armeabi/arm64) | `-PabiSplits=true -PnpuCaptions=<folder> -PlinphoneTapNative` (live captions on the NPU, #834; folder from `scripts/build-sherpa-qnn.sh`) | Lab release keystore (`keystore.properties` on builder; CI produces unsigned candidate only) | F1+F2 landed |
| 2 | Main AAB (Play track, on hold) | `bundleRelease -PabiSplits=true` not required for AAB; split inventory via bundletool gate | Play App Signing (upload key) | Play hold (RELEASING.md) |
| 3 | Non-Play SMS ship APK splits (`B*10+5/+6/+7` reserved offsets) | `-PsmsRoleProof=true -PsmsProofShip=true -PabiSplits=true` | Owner release keystore on lab builder (published asset); VM132 debug-key splits are test-only staging, never the published asset | SMS ship gates in SMS-NONPLAY-RELEASE.md; published asset only after signer verify |
| 4 | `release-evidence.json` + `.sha256` | CI `release-evidence` job (every run) | — | CI green incl. "Assemble release evidence" for the release commit |
| 5 | `SHA256SUMS` over published APKs | Manual at release assembly (lab builder): `sha256sum evensteven-*.apk > SHA256SUMS` | — | — |
| 6 | Toolchain snapshot | CI `snapshot-toolchain` in evidence artifact | — | — |
| 7 | F-Droid APK | Recipe build (disabled) | F-Droid signer | **Not in this build** until FDROID-RECIPE.md §3 rehearsal completes (buildserver clean build remains unproven; lint PASS + scanner 0-problems executed 2026-12-19, scanignore folded in) |

Staged reference (not the release build): VM132 `~/ship-assets2/` holds
signed SMS splits from main `7765b369` (arm64 sha256 `7a880920…`,
vc122) built post-#563-revert for device-sim SMS-P1 use — rebuild from
the release commit at cut time; do not publish the staged copies as the
milestone asset without re-verifying signer/badging.

## Cut checklist (delta to RELEASING.md §4)

1. F1 (#591) fix merged + regression test green (emulator repro from the
   issue or JVM codec tests covering mixed good/bad rows).
2. F2 (#593) ancestor check passes for the release commit.
3. Build all rows of the artifact table from that one commit; record
   bundle/APK SHA-256s + signer digests in the release record.
4. `apksigner verify --print-certs` on every published APK; split
   versionCodes strictly greater than the previous release's.
5. 16K gates green on the exact artifacts (bundle splits + standalone);
   the main APKs also pass `verify-16k-apk.py` with `--require-lib` for
   `libsherpa-onnx-jni.so`, `libQnnHtp.so`, `libQnnSystem.so`,
   `libQnnHtpV79Stub.so` and `libevensteven_tap.so`, and
   `check_npu_captions_apk.py --expect on` (RELEASING.md §4).
6. SIP TLS trust gate green for the release commit (RELEASING.md §4:
   CI job "SIP TLS trust (Mozilla freshness + providers)", or local
   `check_ca_bundle.py --online` + `sip_tls_provider_check.py`).
7. Release-evidence manifest regenerated for the release commit and
   verified (`release-evidence.py verify`).
