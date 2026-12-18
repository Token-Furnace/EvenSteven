# Releasing EvenSteven

EvenSteven publishes a GitHub release only at a milestone, never for every
merge. Everyday test builds come from CI artifacts
(`unsigned-distribution-<sha>`) or the lab builder (VM132). They are never
published as releases. Steve (the owner) approves and publishes every release.

Related documents: [CHANGELOG.md](../CHANGELOG.md),
[SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md) (non-Play SMS asset),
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

- The tag is `v` + `versionName`, for example `v1.2.0`. Android CI already
  fails a tag that does not match `versionName` in `app/build.gradle.kts`.
- Tags are annotated (`git tag -a`), or signed (`git tag -s`) when the owner's
  key is available. The release-draft workflow refuses lightweight tags.
- Pre-releases: `v1.2.0-beta.N` while the milestone is still open,
  `v1.2.0-rc.N` once every milestone issue is closed and only device proof
  and daily use remain. GitHub marks them as pre-releases.
- Between releases `main` carries the next minor with `-dev`, for example
  `1.3.0-dev` after `v1.2.0`. `1.1.9-dev`, the current value, is the
  historical lab name and goes straight to `1.2.0-beta.1` or `1.2.0` in the
  v1.2.0 release PR.

### versionCode

`defaultConfig.versionCode` is the base code `B`. It only ever goes up.

- The release PR of every published version, pre-releases included,
  raises `B` by one. A code is never reused for different bits. Lab and CI
  builds between releases keep the last code and stay test builds.
- Published APKs are built with `-PabiSplits=true`. Each output then gets
  `B * 10 + offset`: universal `+0`, `armeabi-v7a` `+1`, `arm64-v8a` `+2`
  (`app/build.gradle.kts`). For `B = 13`: 130, 131 and 132.
- Never publish an APK built without `-PabiSplits=true`. Its code is `B`
  (13), which is lower than every earlier split code (122 and so on), so
  Android would refuse it as an upgrade.
- Flavours do not change the code. The non-Play SMS asset from
  [SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md) installs as
  `org.evensteven.phone` with the same signer, so it must follow the same
  rule: build it with `-PabiSplits=true` too and publish its universal
  output (`B * 10`). Otherwise a phone on a split APK could not move to it.
- If one ABI ever needs a respin without a new version, raise `B` anyway.
  The offsets leave no room for a second build of the same version.
- `v1.2.0` takes `B = 13`. 12 was used by the last lab builds (fastlane
  `changelogs/12.txt` and `122.txt`).

## 2. Branches

- Release from `main`. The release PR is an ordinary PR: one issue, merged
  by the merge coordinator, CI and the VM132 preflight green on its exact
  head. The tag goes on its merge commit.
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
- Close the milestone when its release is published. Move leftovers to the
  next milestone first, with a one-line reason.
- Label PRs with an `area: *` label plus `bug` where it fits.
  [.github/release.yml](../.github/release.yml) groups the generated release
  notes by those labels; unlabelled PRs land under "Other changes".

### v1.2.0 — Daily driver

The first release. Done when all three P1 goals pass on Steve's phones and
the phones have been used daily for a few days without a release-blocking
bug:

1. SIP over TLS through an authenticated SOCKS5 connection with relay-only
   TURN media (#52, #53).
2. Built-in Tailscale: sign-in, route and two-way audio (#377, #365, #366).
3. The S25 uses EvenSteven as the default SMS/MMS app (#39, #41, #42, #450
   and the ship gates in [SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md)).

Also: foreground service types and cold boot (#2), privacy notice (#4) and
the 16 KB checks (#5).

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
- [ ] `CHANGELOG.md`: move "Unreleased" into `## [X.Y.Z] - YYYY-MM-DD`,
      add a fresh empty "Unreleased" and update the compare links.
- [ ] `fastlane/metadata/android/en-US/changelogs/<code>.txt` for `B` and
      for each published code (`B*10`, `B*10+1`, `B*10+2`), the same text,
      at most 500 characters, users' language.
- [ ] Merged by the merge coordinator; Android CI on `main` is green,
      including "Require 16K-aligned release APK" and "Assemble release
      evidence".

**Tag** (after Steve says go)

```sh
git fetch origin && git switch --detach <release PR merge commit>
git tag -a vX.Y.Z -m "EvenSteven X.Y.Z"   # or -s when signing tags
git push origin vX.Y.Z
```

The tag push runs Android CI on the tag (it rechecks tag = `versionName`)
and [release-draft.yml](../.github/workflows/release-draft.yml), which
creates a DRAFT release with the CHANGELOG section and generated notes.
GitHub never builds or signs the published APKs.

**Sign on the lab builder (VM132)**, from the exact tagged commit, with
`keystore.properties` and the release keystore present only there:

```sh
git checkout --detach vX.Y.Z && git status --porcelain   # must be empty
gradle clean :app:assembleRelease -PabiSplits=true --no-daemon --console=plain
# non-Play SMS asset, only when its ship gates pass:
gradle :app:assembleSmsRoleProofRelease -PsmsRoleProof=true -PsmsProofShip=true -PabiSplits=true --no-daemon --console=plain
```

- [ ] Rename to `evensteven-X.Y.Z-<abi>.apk` (`universal`, `arm64-v8a`,
      `armeabi-v7a`) and, for SMS, the name in SMS-NONPLAY-RELEASE.md.
- [ ] `python3 scripts/verify-16k-apk.py --abi arm64-v8a --require-lib libgojni.so --require-lib libmsamr.so --require-zipalign <apk>`
      on the signed universal and arm64 APKs.
- [ ] `apksigner verify --verbose --print-certs <apk>` on every APK. The
      signer SHA-256 must equal the release certificate digest (section 9).
- [ ] `aapt2 dump badging <apk> | head -1` shows the expected package,
      `versionCode` and `versionName`.
- [ ] `sha256sum evensteven-*.apk > SHA256SUMS` and `sha256sum -c SHA256SUMS`.
- [ ] Install over the previous release on the S25 and the S20 (upgrade
      in place, settings and history kept) and make one SIP and one SIM call.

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

Same checklist with `X.Y.Z-beta.N` or `X.Y.Z-rc.N` as `versionName`, a new
`versionCode` each time and a `## [X.Y.Z-rc.N]` CHANGELOG section. Use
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
4. `versionCode` is the next unused base code across all branches.
5. Delete `release/X.Y` when the next minor ships.

## 7. Release notes

The draft starts with the CHANGELOG section and the generated PR list.
Before publishing, make sure it has:

- Two to five highlights in plain words, what changed for the user.
- Known issues and honest limits (for example MMS receive only, as
  SMS-NONPLAY-RELEASE.md requires), with issue links.
- Upgrade notes: migrations, settings that move, permissions newly asked
  for, which asset to pick (arm64 for current phones, universal if unsure,
  SMS asset only for the default-SMS-app build).
- Verification: the signer certificate SHA-256, how to check `SHA256SUMS`,
  the Android CI run link and the release-evidence manifest.
- No personal data: no phone numbers, account names, hostnames or logs.

## 8. Rollback

- Never delete or move a published tag or release. Users, F-Droid and
  checksums depend on it.
- Android cannot downgrade in place without uninstalling, which loses data.
  Fix forward: ship `vX.Y.Z+1`.
- If a release is harmful, edit its notes with a clear warning at the top
  and link the fix. Keep the assets so the checksums stay verifiable.
- A draft or a tag that never left the lab can be deleted and redone with
  a new `versionCode`.

## 9. Signing key safety

- One release key for the life of the app. Android only upgrades an app
  signed by the same key. A new key means every user uninstalls.
- The keystore and `keystore.properties` live only on the lab builder and
  in the owner's backups. They are never committed (`.gitignore` covers
  `*.keystore`, `*.jks`, `keystore.properties`), never in GitHub secrets
  or CI, never in task packets or logs.
- Keep at least two encrypted offline backups of the keystore and its
  passwords in different places. Test a restore before the first release.
- Publish the release certificate SHA-256 in the first release notes and
  keep it the same afterwards. Users and tools such as AppVerifier and
  Obtainium compare against it.
- Play, if it resumes, uses a separate upload key and Play App Signing
  ([PLAY-READINESS.md](../PLAY-READINESS.md)). F-Droid signs with its own
  key unless it publishes reproducible builds (section 10).
- If the key is lost or exposed, stop releasing and tell Steve. Rotation
  is possible with APK Signature Scheme v3 lineage only while the old key
  is still available.

## 10. Reproducible builds and F-Droid

- CI builds the unsigned standard APK and AAB, a no-AMR F-Droid smoke APK,
  `SHA256SUMS`, a toolchain snapshot and the release-evidence manifest for
  every tag. Keep the CI run link in the release notes.
- The lab-signed APK must come from the same tagged commit and toolchain
  pins (NDK, Go, gomobile, Linphone SDK, bundletool) as CI.
- The F-Droid recipe stays disabled until the rehearsal in
  [FDROID-RECIPE.md](FDROID-RECIPE.md) passes. Pinning a release commit
  happens after the tag.
- When it is enabled, use `UpdateCheckMode: Tags ^v[0-9]+\.[0-9]+\.[0-9]+$`
  so F-Droid ignores `-beta` and `-rc` tags.
- The recipe builds without ABI splits, so F-Droid's code is `B`. That is
  fine while F-Droid signs with its own key (a separate install). Before
  asking F-Droid to ship our signature (reproducible builds), make the
  recipe match the published build: `-PabiSplits=true` and the
  `B * 10 + offset` codes (`VercodeOperation`).
