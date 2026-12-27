# Contributing to EvenSteven

Contributions are very welcome — whether it's bug reports, new VoIP provider presets, translations, or code improvements!

One main, one build (owner rule, 25 Dec): no new flavor, build type, build
property or long-lived branch. Allowed differences are only the remoteControl
switch (off by default), what F-Droid rules force, and CI-only checks that
publish nothing. A phone that cannot do a feature shows it greyed out at run
time instead of getting a separate build.

## Core Safety Rules
Before opening a pull request that touches call routing or telephony:
1. **Never introduce silent fallbacks** between SIP and SIM, or between different SIM cards / SIP accounts.
2. All routing changes must be covered by JVM unit tests in `CallRouterTest.kt` and pass `CallRouterStressTest.kt`.
3. **Zero GMS / Zero Telemetry:** Do not add Firebase, Play Services, analytics, or crash-reporting dependencies.

## Adding or Improving Translations
- Add/edit `app/src/main/res/values-<lang>/strings.xml` and register the locale in `app/src/main/res/xml/locales_config.xml`.
- Run `gradle testDebugUnitTest` — `LocalizationStressTest` automatically verifies XML validity, missing keys, and format placeholders (`%1$s`, `%1$d`).

## Local Verification
```bash
bash scripts/build-sherpa-qnn.sh   # once: makes the live caption engine in app/npu-captions
gradle testDebugUnitTest assembleDebug
```
The app build stops with an error when `app/npu-captions` is missing or out of date. The script
needs `git`, `cmake` and the Android NDK. To build without it, pass `-PengineFree`: that build has
no live captions and no SIP calls.

## Branches and pull requests
Short-lived branch workflow: one pull request into `main` per change, the
branch is deleted after merge, and no lab, release or feature branch lives
beside `main`; no fork. `main` plus the branches of open pull requests;
nothing else stays.
- Before starting a branch, look for an open pull request on the same issue and push there.
- A new branch is pushed only together with its pull request, and the text says why no existing one could take the work (`New-branch: ...`).
- A branch without an open pull request is removed; its commits are kept for 30 days under `refs/salvage/`.
- No secrets, keys, keystores or private data in any commit: this repository is public.

## Remote control is lab-only (`-PremoteControl`)
Remote control (#489) is a developer testing feature: a signed host API
(`scripts/es-remote`) that can read/drive the UI on a lab phone. It is
off by default in every build type and ships only in builds made with
`-PremoteControl=true` (lab builds) — every default artifact (Play,
F-Droid, direct download, `smsRoleProof` release, plain debug) contains
no remote-control server, session manager, key store/loader, switch or
banner. See [docs/REMOTE-CONTROL.md](docs/REMOTE-CONTROL.md) for
pairing, build commands and verification. Rules for contributors:

- Never reference remote-control classes from main callers; go through
  the neutral `LabControl` seam (real in `src/remoteControlOn`, no-op in
  `src/remoteControlOff`, exactly one variant per build).
- `:feature-remotecontrol` is on the classpath only when
  `-PremoteControl=true`. Do not widen it to an unconditional dependency.
- The Tailscale bridge is built twice by
  `scripts/build-tailscale-bridge.sh`: `tailscale-bridge.aar` (no
  remote-control listener, switch-off builds) and
  `tailscale-bridge-lab.aar` (with it behind the `remotecontrol` Go tag,
  switch-on builds).
- After release-affecting changes, run
  `python3 scripts/check_no_remote_control.py <release APK/AAB>` (must
  pass) and on a `-PremoteControl=true` APK (must fail).
