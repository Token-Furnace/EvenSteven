# F-Droid recipe — pinning, toolchain and rehearsal checklist (issue #6)

Status at the pin recorded below: **draft and disabled**
(`disable: Awaiting clean F-Droid buildserver rehearsal` in
`fdroid/org.evensteven.phone.yml`). `scripts/fdroid_checks.py` verdict
`READY` means "the texts in this tree are mutually consistent with the
recipe's stated intentions" — it does **not** mean submittable. The full
source build in F-Droid's build environment is still unproven (see
README), and the recipe must not lose its `disable:` field until the
rehearsal in §3 has actually been run and its receipts recorded in §4.
Lint and scanner receipts from 2026-12-19 apply to the previous source pin
only. They do not verify this pin or its corrected repository URLs; rerun
§3 items 1–2 for the current recipe. The clean buildserver build and the
remaining §3 evidence are still unproven.

## 1. The pin

- `commit:` in the current draft recipe is the open source PR #1630
  head used by the fork build trial. It must be repinned to a permanent
  commit on `main` and rebuilt before the fdroiddata MR is merged. Its
  normal `defaultConfig` declares
  `versionName: 1.1.9-dev` / `versionCode: 15`; the recipe fields match
  those values. The published alpha APK is a different variant: its
  `-Peveryday=1.2.0-alpha.1` build uses application ID suffix `.alpha`
  and an `everydayCode`. F-Droid must build the normal
  `org.evensteven.phone` package, so the alpha APK version and identity
  must not be copied into this recipe without an app-source change.
- Before a stable release tag, bump `versionCode` / `versionName` in the
  normal app source and add the matching fastlane changelog. The PR CI
  `fdroid_checks.py --release-check` requires the new code to exceed
  `main` and the last final tag. Dispatch `fdroid-rehearsal.yml` with a
  branch ref from this repository; it copies the whole source recipe to
  the fork's separate `rehearsal` branch, substitutes the candidate
  commit and version fields, removes `disable:`, and waits for fork CI.
  After a clean rehearsal and approval, tag the source commit. Update
  every mention of the old SHA (`fdroid_checks.py` cannot see doc
  mentions), re-run §3, and only then remove `disable:` from the
  submitted metadata.
  `AutoUpdateMode: Version` / `UpdateCheckMode: Tags ^(v[0-9]+\.[0-9]+\.[0-9]+|v1\.2\.0-alpha\.1)$`
  accepts stable `vMAJOR.MINOR.PATCH` tags and the already-published
  `v1.2.0-alpha.1` source tag. It rejects future `-alpha.2` and `-beta.1`
  tags, so daily prereleases cannot advance F-Droid metadata.
- Why this revision and not the older `b247930…` pin it replaced: every
  recipe sed/grep/property assumption was re-verified against this
  tree (exact `settings.gradle.kts` maven two-line pattern the redirect
  sed expects, `fdroidWithoutAmr` handling, bridge script, gomobile /
  gobind pins) and `fdroid_checks.py` passes on it; the older pin
  predated the `FDROID_WITHOUT_AMR` runtime mirror and the stronger
  checker. Any pin goes stale as main moves — that is expected, and
  the release procedure above is the fix, not repeated bare bumps.

## 2. Toolchain and caches

| Component | Pin | Verified by |
|---|---|---|
| EvenSteven source | draft recipe `commit:` from open PR #1630 (above) | Fork CI can fetch the current PR head; repin to a permanent `main` commit before fdroiddata merge. `recipe_commit_immutable_sha` checks format only |
| NDK | `ndk: 27.2.12479018` | F-Droid supplies `ndk.dir`; guarded prebuild removes only Gradle's `ndkPath` assignment and leaves `ndkVersion` detection intact; bridge script fail-closes NDK < 27 |
| Go (built) | srclib `go@go1.27.4`; `VERSION` + `GOVERSION` tests in recipe. Host bootstrap `go` comes from unpinned `golang-go` apt package or the buildserver image `go` on PATH, with only an executable check | recipe build steps; built Go is pinned, bootstrap Go is not |
| Linphone SDK | srclib `linphone-sdk@5.5.52` + HEAD test `40a0da77…` | recipe prebuild |
| G.729 decoder guard | pinned `g729.c` SHA-256 `8e5af267…`, then `g729-payload-guard.patch` before SDK build | recipe prebuild and APK native marker check |
| gomobile / gobind | identical pseudo-version in recipe, CI and bridge script | `gomobile_pin_consistent` in `fdroid_checks.py` |
| Gradle / AGP / Kotlin | wrapper + catalog pins with `distributionSha256Sum` | repo files |
| fdroidserver (lint) | `fdroidserver==2.4.6` in CI | `.github/workflows/android-ci.yml` |
| JDK | **not pinned** — F-Droid buildserver default assumed; `build-tailscale-bridge.sh` only comments `JAVA_HOME (JDK 17)` and neither script nor recipe checks Java | record `java -version`, `javac -version` and the buildserver image identifier in the rehearsal receipt; do not claim a JDK pin |
| apt bootstrap (`make`, `golang-go` from `trixie-backports`; `build-essential`, `cmake`, `doxygen`, `meson`, `nasm`, `pkgconf`, `python3-pystache`, `python3-six`, `yasm` from the default suite) | **unpinned** — unversioned `apt-get install` resolves at build time | record actual package versions and log from a rehearsal as observations only; this is not a pin, snapshot, or proof of reproducibility |
| Module downloads | Gradle `google()`/`mavenCentral()` and Go proxy fetches are version-pinned, not content-hash-pinned; no cache directory is declared | record fetch behaviour in rehearsal |

The recipe writes `versionSuffix=off` to Gradle properties so the APK uses
the declared `versionName` without a local commit or dirty suffix.

Caches: the recipe assumes a clean `$HOME` (it creates
`$HOME/.m2/repository` for the locally built Linphone artifacts) and
hardcodes `--parallel 6` / `GOMAXPROCS=6`. A rehearsal must confirm
both assumptions on the target buildserver image size.

## 3. Rehearsal checklist (all steps required before `disable:` goes)

1. **Metadata lint** — rerun `bash scripts/lint-fdroid.sh` with
   fdroidserver 2.4.6 (as CI does); record output for this recipe.
2. **Source scanner** — the 2026-12-19 result is historical and predates
   this source pin and URL correction; rerun against the current recipe.
   The prior raw scan flagged 5 problems (both `libmsamr.so` as shared
   libraries, the Linphone Maven URL, and 2 false positives in `.github/ci/*.gradle`
   init scripts where the URL regex captures `new` from `new File(`).
   In the real `fdroid scanner --force` flow, `prepare_source()` runs
   the recipe prebuild **before** scanning: the `rm` of `libmsamr.so`
   and the `mavenLocal()` sed execute in situ (srclib clones + prebuild
   observed end-to-end), leaving exactly the 2 `.github/ci` false
   positives — now covered by `scanignore:` in the recipe (verified:
   full CLI scanner re-run reports both files Ignoring…, 0 problems). Caveats: a raw-tree scan without
   prebuild still flags the `.so` files (reviewers see them in git
   history regardless), and srclib sources themselves are not scanned
   as part of the app scan. Re-run after any recipe change:
   `fdroid scanner --force --verbose org.evensteven.phone` in a tree
   with `srclibs/go.yml` + `srclibs/linphone-sdk.yml` from fdroiddata.
   The recipe's prebuild removes `src/main/jniLibs/*/libmsamr.so` for
   both ABIs and replaces the Linphone Maven repository with a filtered
   `mavenLocal { ... }` block;
   verify those exact scanner findings are gone after `prepare_source()`.
3. **Clean buildserver build** — build the recipe end-to-end in an
   F-Droid buildserver image from the pinned commit: Linphone SDK
   cmake build for `arm64,armv7`, the `mavenLocal { ... }` redirect, the
   Firebase strips in the external srclib, Go bootstrap build, both
   gomobile installs, `scripts/build-tailscale-bridge.sh`. The Linphone
   compile writes `build-android/compile.log`; the recipe prints only
   its last 100 lines on failure and stays quiet on success. CI smoke
   does **not** cover this (it reuses the prebuilt Maven SDK on a
   GitHub runner); record the buildserver image, full log and duration.
4. **AMR policy** — F-Droid variant omits AMR (`rm` in prebuild +
   `fdroidWithoutAmr=true`); confirm the *source-built* Linphone AARs
   do not reintroduce `libmsamr.so`, and record the functional loss
   (no AMR codec in the F-Droid build) where fdroiddata reviewers and
   users will see it.
5. **Both ARM inventories** — grade the resulting APK with
   `scripts/check-distribution.sh <apk> fdroid` (exactly one
   `libgojni.so` + `liblinphone.so` per ABI, zero `libmsamr.so`
   anywhere, tsbridge dex present) and record the inventory.
6. **Play independence** — Gradle excludes Firebase/GMS groups, the
   manifest removes Linphone's Firebase service, and the recipe strips
   Firebase from the source-built SDK. CI smoke admittedly still
   contains GMS/Firebase dex refs from the *prebuilt* AAR it reuses;
   the rehearsal build must dex-scan its own output for
   `com.google.firebase` / `com.google.android.gms` references and
   record the result — text excludes alone are not the proof.
7. **16 KiB** — `scripts/verify-16k-apk.py --abi arm64-v8a
   --require-lib libgojni.so --require-zipalign <apk>` on the
   rehearsal artifact (the recipe reaches the check only indirectly,
   via the Gradle `preBuild` gate; grade the bytes directly).
8. **Startup** — install the rehearsal APK without Play services,
   cold-start, and confirm capability reporting / no Play dependency
   at runtime (issue #24 territory; record the check, don't assume it).

## 4. Receipts to record for a submission

Pinned commit + tags; buildserver image identifier; fdroidserver and
scanner versions and outputs; full build log location; the §3.5 native
inventory; artifact SHA-256 for every ABI artifact; source-tree hash
of the pinned checkout; observed toolchain versions and raw outputs
(JDK actually used: `java -version` and `javac -version`; NDK
`Pkg.Revision`; Go bootstrap and built-Go versions;
gomobile/gobind `go version -m`; `cmake --version`;
`dpkg-query -W` for every package in `sudo:`); and who ran the
rehearsal and when. These are observations from one environment, not
pins: do not call a local rehearsal reproducible or claim that a
later F-Droid buildserver will resolve the same versions. Without
these, the recipe stays
disabled regardless of checker verdicts.

## 5. How to check this doc differently

`python3 scripts/fdroid_checks.py .` (expect `READY` with only the
`disable:` warning), `python3 scripts/test_fdroid_checks.py`, and
`git show <pinned>:app/build.gradle.kts` version fields against the
recipe's. The checker is a text-needle validator over the working
tree: it never executes the recipe, looks at the pinned tree, or
inspects the external srclibs — §3 exists precisely because those
proofs cannot be faked by a checker pass.
