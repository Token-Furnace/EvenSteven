# Releasing EvenSteven

EvenSteven publishes a GitHub release only at a milestone, never for every
merge. Everyday test builds come from CI artifacts
(`unsigned-distribution-<sha>`) or the lab builder (VM132). They are never
published as releases. Steve (the owner) approves and publishes every release.

Related documents: [CHANGELOG.md](../CHANGELOG.md),
[RELEASE-BUILD-LIST.md](RELEASE-BUILD-LIST.md) (artifact list + account-fix gates),
[SMS-ROLE-DUTIES.md](SMS-ROLE-DUTIES.md) (carrier-SMS role duties),
[FDROID-RECIPE.md](FDROID-RECIPE.md),
[PLAY-READINESS.md](../PLAY-READINESS.md) (Play is on hold) and
[PRIVACY.md](../PRIVACY.md).

## 1. Versions

### Version name and tag (SemVer)

| Change since the last release | Bump | Example |
|---|---|---|
| Breaking for users: data or settings migration that cannot be undone, removed feature, new minimum Android version, new signing key (avoid) | MAJOR | `v2.0.0` |
| A milestone: new user-facing capability or a set of them | MINOR | `v1.2.0` |
| Important fixes only, no new features | PATCH | `v1.2.1` |

- The tag is `v` + `versionName`, for example `v1.2.0`. Android CI and the
  release-draft workflow both fail a tag that does not match `versionName`
  in `app/build.gradle.kts` on the tagged commit.
- Tags are annotated (`git tag -a`), or signed (`git tag -s`) when the owner's
  key is available. The release-draft workflow warns in the draft about a
  lightweight tag but does not fail (the tag could not be replaced anyway).
- **Version tags are permanent.** Repository ruleset
  [29933655](https://github.com/WikiSteve/EvenSteven/rules/29933655)
  "Release tags are immutable (v*)" blocks deleting, moving and
  force-updating any tag matching `refs/tags/v*`. Creating a tag is allowed.
  It has **no bypass actors, by design**: agents work with Steve's account,
  so an admin bypass would also let agents move a release tag. Only Steve,
  in the GitHub UI (Settings, Rules, Rulesets), can switch it off, and only
  for the case in "Recovery" below. Consequences:
  - A mistyped or misplaced `v*` tag stays forever. Its version number is
    burned; release the next one (see "Recovery").
  - Only Steve, or the lane Steve names in the release issue, pushes `v*`
    tags. Agents never create `v*` tags, not even for tests: use another
    prefix (`lab/...`) for anything that is not a release.
  - Push exactly one tag by name (`git push origin vX.Y.Z`). Never
    `git push --tags` or `--follow-tags`: a stale local `v*` tag would become
    permanent, and GitHub starts no workflows when more than three tags are
    pushed at once.
- Use `v1.2.0-alpha.N` for early testing and `v1.2.0-beta.N` for broader testing
  while the milestone is still open. Use
  `v1.2.0-rc.N` once every milestone issue is closed and only device proof
  and daily use remain. GitHub marks them as pre-releases.
- Between releases `main` carries the next minor with `-dev`, for example
  `1.3.0-dev` after `v1.2.0`. `1.1.9-dev`, the current value, is the
  historical lab name and changes to the chosen pre-release or final version in the
  v1.2.0 release PR.

### versionCode

`defaultConfig.versionCode` in `app/build.gradle.kts` is the base code `B`.
It only ever goes up, and a code is never reused for different bits.
The F-Droid `1.1.9-dev` recipe uses `B = 15`. Reserve that code for this
build: every later F-Droid version of `org.evensteven.phone`, including
`v1.2.0`, needs a new base code of at least 16. Each published pre-release
and stable release raises it again.
Android refuses to install an APK over one with a higher code
(`INSTALL_FAILED_VERSION_DOWNGRADE`) or a different signer
(`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), and a downgrade needs an uninstall,
which loses the user's data.

- The release PR of every published version, pre-releases included,
  raises `B` by one. Lab and CI builds between releases keep the last code
  and stay test builds; they are never published.
- Published APKs are built with `-PabiSplits=true`. Each output then gets
  `B * 10 + offset` (`app/build.gradle.kts`).
- Do not publish an upstream-signed APK built without `-PabiSplits=true`
  under the current version scheme. Its code is `B` (15 today), lower than
  earlier split codes (122 and so on), so Android refuses it as an upgrade.
  Before reproducible F-Droid signing, make the F-Droid recipe and upstream
  release produce the same APK and versionCode.
- If one asset ever needs a respin without a new version, raise `B`
  anyway. The offsets leave no room for a second build of the same version.
- History: lab builds used 9 to 12 and the split codes 102, 112 and 122
  (fastlane `changelogs/`). The base sits at 15 or higher for everything
  (carrier SIM texting joined the normal app, #1299); the F-Droid
  `1.1.9-dev` build uses 15 and the next version takes at least 16.

| Build | Package | versionName | versionCode | Status |
|---|---|---|---|---|
| Standard universal APK | `org.evensteven.phone` | `X.Y.Z` | `B*10` | published |
| Standard `armeabi-v7a` APK | `org.evensteven.phone` | `X.Y.Z` | `B*10+1` | published |
| Standard `arm64-v8a` APK | `org.evensteven.phone` | `X.Y.Z` | `B*10+2` | published |
| Alpha, beta or rc | as above | `X.Y.Z-alpha.N`, `X.Y.Z-beta.N`, `X.Y.Z-rc.N` | own `B`, same offsets | published as pre-release |
| Build without `-PabiSplits=true` (CI, lab, F-Droid recipe) | `org.evensteven.phone` | `X.Y.Z` | `B` | never published by us |
| F-Droid source build (initial recipe) | `org.evensteven.phone` | `1.1.9-dev` | 15 | verification build; signing decision pending |
| F-Droid reproducible release | `org.evensteven.phone` | `X.Y.Z` | matches the signed upstream APK exactly | planned (section 10) |
| Play AAB (on hold) | `org.evensteven.phone` | `X.Y.Z` | `B*10` with `-PabiSplits=true` | Play only, Play App Signing |

Worked example, if all three stages are published after the F-Droid
`1.1.9-dev` build: `v1.2.0-beta.1` uses `B = 16` (160 to 162),
`v1.2.0-rc.1` uses `B = 17` (170 to 172), and `v1.2.0` uses `B = 18`
(180 to 182). Every step upgrades in place. If a stage is skipped, use
the next unused base code instead; never reserve or reuse a code by name.

Carrier SIM texting is part of the normal app (one main, #1299 merge), so
there is exactly one artifact family: the standard offsets above, no
reserved SMS codes and no `+5/+6/+7` ship scheme. The current base `B` is
15; the next published standard-package version takes at least 16 (phones
carry split codes 122/127; Play needs 150+).

## 2. Branches

- Release from `main`. The release PR is an ordinary PR: one issue, merged
  by the merge coordinator, CI and the VM132 preflight green on its exact
  head. The tag goes on its merge commit.
- **Merge freeze.** `main` requires branches to be up to date with the
  required checks "build-and-test" and "Require 16K-aligned release APK"
  green (branch protection, admins included). From the moment the release
  PR is opened until its tag is pushed, the merge coordinator merges nothing
  else to `main`. Otherwise the release PR goes stale after every merge, and
  code that never had device proof ends up in the tagged commit.
- For a final after an rc, the release commit may differ from the tested
  rc only in the version, CHANGELOG and fastlane changelogs:
  `git diff --stat vX.Y.Z-rc.N <release merge commit>` must list only
  `app/build.gradle.kts`, `CHANGELOG.md` and
  `fastlane/metadata/android/en-US/changelogs/*`. If anything else changed,
  cut another rc or release from `release/X.Y`.
- `release/X.Y` exists only for a hotfix to a published `vX.Y.*` while
  `main` already holds work that must not ship (section 6).
- No long-lived develop or release branches.

## 3. Milestones and labels

- One GitHub milestone per minor release (`v1.2.0 — Daily driver`,
  `v1.3.0 — Next`). It states the acceptance in one paragraph.
- Every issue that must be done for that release is assigned to it.
  Anything not assigned does not block the release.
- `release gate` marks an issue that blocks the release by itself. Use it
  sparingly: the release goals and the safety checks, not every bug.
- Close the milestone when its release is published. GitHub never closes a
  milestone by itself, even at 100%. Move leftovers to the next milestone
  first, with a one-line reason.
- Label PRs with an `area: *` label plus `bug` where it fits.
  [.github/release.yml](../.github/release.yml) groups the generated release
  notes by those labels; unlabelled PRs land under "Other changes" (they
  are still listed). The merge coordinator adds the label before merging.
  Labels named in `release.yml` must exist: rename or delete a label only
  together with `release.yml`.
- **Feature PRs do not edit `CHANGELOG.md`.** Many lanes merge in parallel
  and a shared "Unreleased" list would conflict on almost every PR. The
  release manager writes the CHANGELOG section in the release PR, from the
  milestone's closed issues and the generated notes. To preview those notes
  without creating anything:
  `gh api -X POST repos/WikiSteve/EvenSteven/releases/generate-notes -f tag_name=vX.Y.Z -f target_commitish=main --jq .body`
  (add `-f previous_tag_name=<last final tag>` after the first release).

### v1.2.0 — Daily driver

The first release. Scope is confirmed and features are frozen: anything not
listed here goes to v1.3.0. Done when these pass on Steve's phones and the
phones have been used daily for a few days without a release-blocking bug:

1. Release blockers: Bluetooth call audio and route switching (#831), visible
   reason for a failed call (#833), per-account ringtone (#844).
2. SIP video calling.
3. Call screening with spam lists and per-line settings (#957, #958).
4. Solid texting between SIM and SIP lines in both directions: accurate
   multi-part texts, pictures, and failures that are shown (#41, #42, #450,
   #738, #747, #803, #804, #925, #935, #950, #952, #962, #964, #973, #974,
   #1014; ship gates in [SMS-ROLE-DUTIES.md](SMS-ROLE-DUTIES.md),
   which links the test matrix).
5. SIP call transcription, including the live API stream (#834).
6. Lines and texts survive app updates (#1002, #1003).
7. Calling over Tailscale, SOCKS5 and relay (#52, #53, #377, #365, #366).

Checks: call encryption (#50), local relay security (#491), privacy policy
(#4), landscape controls (#678) and published source that matches the build.

## 4. Release checklist

The release manager (Steve, or the lane Steve names) opens one issue,
"Release vX.Y.Z", and copies this list into it.

**Ready**

- [ ] Every issue in the milestone is closed with proof, or moved with a
      reason that Steve accepted.
- [ ] Steve has confirmed the device proof on the S25 and the S20 for the
      milestone goals, and for a minor release a few days of daily use.
- [ ] `PRIVACY.md` and the in-app notice match what the build does (new
      data flows, permissions, endpoints).

**Release PR** (title `release: vX.Y.Z`, refs the release issue)

- [ ] `app/build.gradle.kts`: `versionName = "X.Y.Z"` and `versionCode`
      raised by one.
- [ ] `CHANGELOG.md`: move "Unreleased" into `## [X.Y.Z] - YYYY-MM-DD`
      (written from the generated notes, section 3), add a fresh empty
      "Unreleased" and update the compare links.
- [ ] `fastlane/metadata/android/en-US/changelogs/<code>.txt` for `B` and
      for each published code (`B*10`, `B*10+1`, `B*10+2`), the same text,
      at most 500 characters, users' language.
- [ ] Merged by the merge coordinator; Android CI on `main` is green,
      including "Require 16K-aligned release APK" and "Assemble release
      evidence".
- [ ] SIP TLS trust gate: the Android CI job "SIP TLS trust (Mozilla
      freshness + providers)" is green for the release commit (or run
      `python3 -I scripts/check_ca_bundle.py --online` and
      `python3 -I scripts/sip_tls_provider_check.py` locally and confirm
      every provider verifies against a fresh bundle).

**Tag** (after Steve says go). The tag cannot be undone, so check first:

```sh
git fetch origin && git switch --detach <release PR merge commit>
git log -1 --format='%H %s'                  # the release PR's merge commit
git merge-base --is-ancestor HEAD origin/main && echo on-main
grep -E '^ *version(Name|Code) =' app/build.gradle.kts   # X.Y.Z and the new B
git ls-remote --tags origin 'v*'             # the new tag is not there yet
git tag -a vX.Y.Z -m "EvenSteven X.Y.Z"      # or -s when signing tags
git push origin vX.Y.Z                       # this one tag, never --tags
```

The tag push runs Android CI on the tag (it rechecks tag = `versionName`)
and [release-draft.yml](../.github/workflows/release-draft.yml), which
creates a DRAFT release with the CHANGELOG section and generated notes
(for a final release, all PRs since the previous final release). Problems
it can survive (lightweight tag, no CHANGELOG section, commit not on
`main` or `release/X.Y`) appear as warnings at the top of the draft.
Branch protection does not apply to tags, so nothing blocks the draft when
Android CI fails on the tag: check it yourself.
GitHub never builds or signs the published APKs.

- [ ] Android CI on the tag is green, including "Assemble release evidence".
- [ ] The draft exists, as a pre-release for `-alpha`/`-beta`/`-rc` tags.

**Sign on the lab builder (VM132)**, from the exact tagged commit, with
`keystore.properties` and the release keystore present only there:

```sh
git checkout --detach vX.Y.Z && git status --porcelain   # must be empty
# With the two report certificate settings from section 9, or there is no Send button.
# Every build except engine-free and F-Droid carries the live caption engine.
# This script fills app/npu-captions (every file is checked against a pinned
# hash); without it Gradle stops.
sdkmanager "ndk;30.0.16248370" "cmake;3.31.6"   # once; the script refuses other versions
bash scripts/build-sherpa-qnn.sh "$HOME/npu-captions"
gradle clean :app:assembleRelease -PabiSplits=true -PnpuCaptions="$HOME/npu-captions" -PlinphoneTapNative --no-daemon --console=plain
# the same build without live captions (no NPU engine bundled at all) simply
# omits -PnpuCaptions; engine-free and F-Droid builds must never set it
# non-Play SMS asset no longer exists: carrier SIM texting is part of the
# normal release (one main, #1299), so the release APKs above carry it and
# the standard versionCode offsets apply (section 1).
```

- [ ] Rename to `evensteven-X.Y.Z-<abi>.apk` (`universal`, `arm64-v8a`,
      `armeabi-v7a`).
- [ ] `python3 scripts/verify-16k-apk.py --abi arm64-v8a --require-lib libgojni.so --require-lib libmsamr.so --require-lib liblinphone.so --require-lib libsherpa-onnx-jni.so --require-lib libQnnHtp.so --require-lib libQnnSystem.so --require-lib libQnnHtpV79Stub.so --require-lib libevensteven_tap.so --require-lib libevensteven_codecs.so --require-zipalign <apk>`
      on the signed universal and arm64 APKs, the non-Play SMS ones included
      (CI: "Build and verify published release splits" and "Verify non-Play SMS
      ship splits (16 KiB)"). `libQnnHtpV79Skel.so` is the Hexagon DSP skeleton,
      not an Android library, so it is not required.
- [ ] `python3 scripts/check_npu_captions_apk.py <apk> --expect on` on the same
      APKs (CI runs it after the 16 KiB gate): the four libQnn files and
      libsherpa-onnx-jni.so sit in lib/arm64-v8a with the pinned hashes and
      nowhere else, no libmoonshine*, no libonnxruntime*, and the licence and
      notice assets are present. Builds without the switch run it with
      `--expect off`.
- [ ] When built, the engine-free release splits: the same verify-16k command
      without `libsherpa-onnx-jni.so`, `libQnn*`, `libevensteven_tap`,
      `libevensteven_codecs` and `liblinphone.so` (CI: "Build and verify
      engine-free release splits"). Those builds do not carry captions.
- [ ] `apksigner verify --verbose --print-certs <apk>` on every APK. The
      signer SHA-256 must equal the release certificate digest (section 9).
      Without `keystore.properties` Gradle silently builds an unsigned
      `app-*-release-unsigned.apk`; that is never a release asset.
- [ ] `aapt2 dump badging <apk> | head -1` shows the expected package,
      `versionCode` and `versionName`.
- [ ] `sha256sum evensteven-*.apk > SHA256SUMS` and `sha256sum -c SHA256SUMS`.
- [ ] Install over the previous release on the S25 and the S20 (upgrade
      in place, settings and history kept) and make one SIP and one SIM call.
      `adb install -r` must succeed without `-d`; needing `-d` means a code
      problem (Recovery).

**Publish**

- [ ] Upload the APKs, `SHA256SUMS` and the CI release-evidence manifest
      to the draft (`gh release upload vX.Y.Z <files> -R WikiSteve/EvenSteven`).
- [ ] Complete the notes (section 7) and paste the certificate digest.
- [ ] Steve reviews the draft and publishes it. A final release becomes
      "Latest"; pre-releases never do.
- [ ] Close the milestone, close the release issue.
- [ ] Follow-up PR: `main` to the next `-dev` name. For F-Droid, pin the
      tagged commit as [FDROID-RECIPE.md](FDROID-RECIPE.md) describes.

## 5. Pre-releases

Same checklist with `X.Y.Z-alpha.N`, `X.Y.Z-beta.N` or `X.Y.Z-rc.N` as `versionName`, a new
`versionCode` each time and a matching CHANGELOG section. Use
them to get a signed build onto test phones under real upgrade conditions
before the final. An rc that passes becomes the final with only the
version name, code and CHANGELOG changed; no other code changes between
the last rc and the final.

## 6. Hotfixes (patch releases)

Only for an important fix: a crash, a call or message lost, a privacy or
security problem, or a broken upgrade.

1. Fix it on `main` first (normal PR) unless `main` no longer has the code.
2. If `main` holds nothing unreleased worth holding back, release
   `vX.Y.Z+1` from `main` as usual.
3. Otherwise: `git switch -c release/X.Y vX.Y.Z`, cherry-pick the fix with
   `-x`, open the release PR against `release/X.Y` and run Android CI on
   that branch with "Run workflow" (it does not run on PRs to other
   branches). The tag push runs it again.
4. `versionCode` is the next unused base code across all branches, and
   `main` must then go above it (worked example in section 1).
5. `release/X.Y` has no branch protection and no PR CI: get Steve's review
   and a green manual Android CI run on the exact head before merging.
6. Forward-port the CHANGELOG section of the hotfix to `main`.
7. Delete `release/X.Y` when the next minor ships.

## 7. Release notes

The draft starts with the CHANGELOG section and the generated PR list.
Before publishing, make sure it has:

- Two to five highlights in plain words, what changed for the user.
- Known issues and honest limits (for example MMS receive only, as
  SMS-NONPLAY-RELEASE.md requires), with issue links.
- Upgrade notes: migrations, settings that move, permissions newly asked
  for, which asset to pick (arm64 for current phones, universal if unsure).
- Verification: the signer certificate SHA-256, how to check `SHA256SUMS`,
  the Android CI run link and the release-evidence manifest.
- No personal data: no phone numbers, account names, hostnames or logs.

## 8. Recovery: if something goes wrong

General rules: never delete or move a published tag or release (users,
F-Droid and checksums depend on them, and ruleset 29933655 blocks tag
changes anyway). Android cannot downgrade in place without uninstalling,
which loses data, so fix forward with a new version. Write down what
happened in the release issue.

| What went wrong | What to do |
|---|---|
| Tag name mistyped (`v1.2`, `v1.2.O`, `V1.2.0`, `1.2.0`) | It stays. The release-draft workflow fails on a malformed `v*` name and makes no draft; tags without `v` trigger nothing. Note it in the release issue and push the right tag. |
| Well-formed tag on the wrong commit, versionName differs | Android CI and release-draft fail; no draft. That version number is burned: skip it, release the next patch (or next `-rc.N`) with a new release PR and `B + 1`. |
| Well-formed tag on the wrong commit, versionName matches (for example the PR head instead of the merge commit, or an older commit) | If `git diff --stat <tag> <intended commit>` is empty the bits are the same: go ahead. Otherwise do not publish; delete the draft (deleting a draft does not touch the tag); burned, release the next version. |
| Tag pushed before the release PR merged or before Steve said go | Same as above: if the tagged commit is not the approved one, burned. |
| Stray `v*` tag pushed by an agent or by `git push --tags` | Stays. If a draft was made, delete the draft. If its name is a future version, that version is burned. |
| A tag that never produced anything must truly go (exceptional) | Steve alone, in the UI: set ruleset 29933655 to Disabled, delete the tag, set it back to Active at once, and record it in the release issue. Never for a tag that has a published release or that anyone downloaded. |
| Lightweight tag | Warning in the draft only. Go ahead. |
| release-draft failed for a transient reason (API, runner) | "Re-run failed jobs" on the run. |
| release-draft failed because of a bug in the workflow | Fix the workflow on `main` (normal PR), then Actions, Release draft, "Run workflow" on `main` with the tag. It checks out the tag and uses the fixed workflow. Or make the draft by hand: `gh release create vX.Y.Z --draft --verify-tag --generate-notes --title "EvenSteven X.Y.Z" -R WikiSteve/EvenSteven` (add `--prerelease` for `-alpha`/`-beta`/`-rc`). |
| Draft missing, deleted or wrong | Delete the wrong draft, then "Run workflow" with the tag. The workflow never changes an existing release or draft. |
| CHANGELOG section missing on the tagged commit | The draft carries a warning; write the notes in the draft, and add the section to `CHANGELOG.md` on `main` in the next PR. No new tag needed. |
| Android CI failed on the tag | Flaky: re-run. Real failure: do not publish; fix on `main` and release the next version. |
| Wrong asset uploaded to the draft | Before publishing: `gh release delete-asset` and upload again, then regenerate `SHA256SUMS`. After publishing: never replace an asset; publish a new version. |
| Upgrade refused on a phone (`INSTALL_FAILED_VERSION_DOWNGRADE`) | A code was not higher than the installed one (no `-PabiSplits=true`, SMS asset offsets, or a reused `B`). Do not publish; rebuild correctly, which needs a new version if the code must change. |
| Upgrade refused (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`) | Different signer: the phone has a lab or F-Droid build signed with another key, or the wrong key was used. Check the certificate digest. Users moving between F-Droid's build and ours must uninstall. |
| Published release is harmful | Keep it and its assets (checksums stay verifiable). Put a clear warning at the top of its notes linking the fix, mark the previous good release as "Latest" if needed, and ship `vX.Y.Z+1` fast. |
| Signing key lost | Stop releasing and tell Steve. Restore from the offline backups (section 9). Without a backup, existing installs can never be upgraded: a new key means a new release line that every user must uninstall to get, announced loudly. |
| Signing key exposed | Stop releasing and tell Steve. Rotate with APK Signature Scheme v3 lineage (`apksigner rotate`) while the old key is still available, publish the new certificate digest and say so in the notes. |
| F-Droid build or check fails | Fix the recipe in the fdroiddata merge request; it is pinned to the tag's commit. If our source must change, that is a new version and tag. |
| F-Droid version mismatch (name or code it reads differs from the tag) | F-Droid reads `versionName`/`versionCode` from `app/build.gradle.kts` at the tag, so this only happens with a wrong tag commit (see above) or a recipe regex problem. Fix the recipe, never the tag. |

## 9. Signing key safety

- One release key for the life of the app. Android only upgrades an app
  signed by the same key. A new key means every user uninstalls.
- The keystore and `keystore.properties` live only on the lab builder and
  in the owner's backups. They are never committed (`.gitignore` covers
  `*.keystore`, `*.jks`, `keystore.properties`), never in GitHub secrets
  or CI, never in task packets or logs.
- Keep at least two encrypted offline backups of the keystore and its
  passwords in different places. Test a restore before the first release.
- Before the first release, Steve confirms that the key in VM132's
  `keystore.properties` is the release key, and records its certificate
  SHA-256 here and in the release issue. Phones holding lab builds signed
  with any other key must uninstall once to move to the release line.
- Publish the release certificate SHA-256 in the first release notes and
  keep it the same afterwards. Users and tools such as AppVerifier and
  Obtainium compare against it.
- Play, if it resumes, uses a separate upload key and Play App Signing
  ([PLAY-READINESS.md](../PLAY-READINESS.md)). F-Droid signs with its own
  key unless it publishes reproducible builds (section 10).
- If the key is lost or exposed, stop releasing and tell Steve. Rotation
  is possible with APK Signature Scheme v3 lineage only while the old key
  is still available.

### Client certificate for private problem reports (#828)

The "Send" button in Report a problem exists only in builds that are given a
TLS client certificate for the report intake. Two settings name PEM files
outside the source tree:

| Gradle property | Environment variable | File |
|---|---|---|
| `reportClientCertFile` | `EVENSTEVEN_REPORT_CLIENT_CERT_FILE` | one X.509 certificate |
| `reportClientKeyFile` | `EVENSTEVEN_REPORT_CLIENT_KEY_FILE` | its private key, PKCS#8 (`BEGIN PRIVATE KEY`), no password |

- Give both or neither. One alone, an unreadable file, a file inside the
  source tree or a key that does not belong to the certificate stops the build.
- Neither (CI, F-Droid, source and debug builds): the app offers only GitHub
  and Share and never contacts the intake.
- The build writes both into `app/build/` and packages them as the asset
  `report-client.pem`. Run `gradle clean` afterwards on a shared machine, and
  do not turn on a shared Gradle build cache for such a build.
- Anyone can extract the certificate from the APK. It is a filter against
  scanners, not proof of a genuine app, and must not open anything else.
  Never use the signing key or any other key for it.
- To replace it, let the intake accept the new and the old certificate until
  the old releases are no longer used.

## 10. Reproducible builds and F-Droid

- **The report certificate (section 9) affects reproducibility.** An APK built
  with it contains one extra file, `assets/report-client.pem`, that nobody can
  rebuild from source. Everything else is the same. So F-Droid's build cannot
  match that APK and cannot ship our signature for it. F-Droid signing with its
  own key is not affected; its builds have no Send button. To publish a
  reproducible APK, build it without the certificate. CI also builds without it,
  so compare a CI APK with the published one apart from that file.

- CI builds the unsigned standard APK and AAB, a no-AMR F-Droid smoke APK,
  `SHA256SUMS`, a toolchain snapshot and the release-evidence manifest for
  every tag. Keep the CI run link in the release notes.
- The lab-signed APK must come from the same tagged commit and toolchain
  pins (NDK, Go, gomobile, Linphone SDK, bundletool) as CI.
- The F-Droid recipe stays disabled until the rehearsal in
  [FDROID-RECIPE.md](FDROID-RECIPE.md) passes. Pinning a release commit
  happens after the tag.
- When it is enabled, change `UpdateCheckMode: Tags` in
  `fdroid/org.evensteven.phone.yml` to
  `UpdateCheckMode: Tags ^v[0-9]+\.[0-9]+\.[0-9]+$` so F-Droid ignores
  `-alpha`, `-beta` and `-rc` tags. The draft recipe today has plain `Tags`, which
  would pick up pre-releases.
- F-Droid shows `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`
  for the code it builds (`B`), so that file must exist in the tagged
  commit; the release PR adds it (section 4).
- The initial F-Droid trial recipe builds without ABI splits at code 15.
  Before F-Droid can ship our release signature through reproducible builds,
  make the recipe match a published upstream APK: `-PabiSplits=true` and the
  `B * 10 + offset` codes (`VercodeOperation`).

### Everyday GitHub test builds for 1.2.0

The Everyday test releases workflow handles alpha and beta only. Its APK is
**EvenSteven Alpha** (`org.evensteven.phone.alpha`). This test package has its
own signing identity and data. Keep the ordinary app as the default for calls
and messages. Never submit this artifact to Play. Production signing belongs
to a separate human-approved publisher.

At 16:17 UTC daily, or by dispatch on main, the workflow checks Android CI on
the newest successful main push still on main and pins that commit through publication. It skips a commit already published as an alpha. It uses
the approved alpha.1 draft above Install and verify, replaces the obsolete
download details, and links the first comparison from 2288b4308. Later alphas include bounded notes since the previous alpha. Only the isolated signer
uses the main-only everyday-test environment. EVERYDAY_P12 is the base64
test keystore and EVERYDAY_PASS its password. The SHA-256 pin is public.
The emulator installs the signed APK without Play and watches the launch.
The metadata writer checks the tested digest and ancestry again before publication.

Set repository variable EVERYDAY_OFF=true to stop new runs. Cancel any
in-flight run separately. Check failed Actions notifications, draft assets
and tags before retrying. Never move an existing tag or replace a published APK.

Beta dispatch is disabled until signed evidence is verified with a pinned public key. Leave FURNACE_BETA_EVIDENCE unset. The proposed independent Furnace collector supplies the
FURNACE_BETA_EVIDENCE repository variable and sends repository_dispatch
event everyday-beta-evidence. Dispatch payloads cannot supply results.
Only grant variable writes to the trusted operator or collector, never to the
build or signing jobs. The JSON object contains alpha (published tag) and
cases keyed by the 18 case names in scripts/everyday.py plus upgrade.
Each run and check must come from an independently verified free Furnace
seat receipt. See scripts/test_everyday.py for the exact field layout.
Never copy fixtures into settings. The collector must verify actual job
ownership, exit, return digest, emulator and artifacts before export.
Without the collector, leave the variable unset. An open beta: blocker
prevents promotion. A beta reuses the tested APK byte for byte, including
its alpha version name. The first alpha has no upgrade baseline.

For receipt export, use a reviewed copy of `python3 -I scripts/everyday.py collect`
on the independent Furnace controller with a JSON object on stdin. Its keys
are alpha, commit, apk, previous_apk (the latter two are SHA-256 values) and
jobs (CSV case ID or upgrade to the independent h check job ID). The export
reads the controller's saved files, free route ledger and counted verdict.
Declare beta-results.json plus each referenced proof with --result. In that
file each CSV case maps to case, commit, apk, verdict, black_box, proof and
proof_sha256. Upgrade additionally requires previous_apk, data_retained
and in_place. CHECK.md must identify each verified case and report digest.
No test account, number or screenshot belongs in the GitHub variable.
