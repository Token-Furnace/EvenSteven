# Contributing to EvenSteven

Contributions are very welcome — whether it's bug reports, new VoIP provider presets, translations, or code improvements!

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
gradle testDebugUnitTest assembleDebug
```

## Branches and pull requests
`main` plus the branches of open pull requests; nothing else stays.
- Before starting a branch, look for an open pull request on the same issue and push there.
- A new branch is pushed only together with its pull request, and the text says why no existing one could take the work (`New-branch: ...`).
- A branch without an open pull request is removed; its commits are kept for 30 days under `refs/salvage/`.
- No secrets, keys, keystores or private data in any commit: this repository is public.

## Remote control is lab/debug only
Remote control (#489) is a developer testing feature: a signed host API
(`scripts/es-remote`) that can read/drive the UI on a lab phone. It ships
in debug/lab builds only — every release artifact (Play, F-Droid, direct
download, `smsRoleProof` release) contains no remote-control server,
session manager, key store/loader, switch or banner. See
[docs/REMOTE-CONTROL.md](docs/REMOTE-CONTROL.md) for pairing, build
commands and verification. Rules for contributors:

- Never reference remote-control classes from main/release callers; go
  through the neutral `LabControl` seam (real in `src/debug`, no-op in
  `src/release`, both variants always together).
- `:feature-remotecontrol` is consumed with `debugImplementation` only.
  Do not widen it to `implementation`.
- The Tailscale bridge is built twice by
  `scripts/build-tailscale-bridge.sh`: `tailscale-bridge.aar` (no
  remote-control listener, release) and `tailscale-bridge-lab.aar`
  (with it behind the `remotecontrol` Go tag, debug only).
- After release-affecting changes, run
  `python3 scripts/check_no_remote_control.py <release APK/AAB>` (must
  pass) and on a debug APK (must fail).
