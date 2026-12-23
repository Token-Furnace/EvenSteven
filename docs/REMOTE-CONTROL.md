# Remote control (lab/debug builds only)

Remote control is a developer testing feature (#489), not a shipping
feature. It lets a paired host computer drive the app on a test phone for
automated/background UI testing: read the current screen (`seen`), tap /
type / press keys (`act`), poll the local event stream (`events.poll`),
check liveness (`ping`/`status`) and place test calls (`dial`, with
emergency numbers refused). The host side is `scripts/es-remote`
(Ed25519-signed requests over an adb-forwarded loopback connection, or a
direct tailnet connection); the API catalog and schemas live in
[`docs/remote-api/`](remote-api/README.md).

**Every release artifact excludes it entirely** — Play bundle/APK, F-Droid
builds, direct-download (`assembleRelease`/`bundleRelease`) builds,
engine-free release builds and the `smsRoleProof` *release* variant ship
no remote-control server, session manager, key store/loader, settings
switch or banner. Debug/lab builds keep all of it, unchanged. The
`smsRoleProof` flavor follows its build type: `smsRoleProofDebug` has
remote control, `smsRoleProofRelease` does not. A provisioning marker
left on a phone by an older debug build has no effect in a release build
(the release code never reads it).

## Why releases exclude it

Remote control can read and operate the app's screens, including saved
captions/transcripts, for as long as a session is active. That power is
appropriate on a lab phone a developer controls; it has no place in an
artifact distributed to end users. The exclusion is at build time (source
sets and a debug-only module, below), not a runtime switch: there is no
flag, setting, intent or leftover file that can turn remote control on in
a release build.

## How the split works (for contributors)

- Real implementation: `:app` `src/debug` (package
  `org.evensteven.phone.remote`) plus the `:feature-remotecontrol` module,
  consumed by `:app` with `debugImplementation` only — release variants
  never put that jar on their runtime classpath.
- Shared callers (`EvenStevenApp`, `SipForegroundService`, `MainActivity`,
  in-call screens/sheets, `UnifiedCallCoordinator`) talk only to the
  neutral `LabControl` seam in `org.evensteven.phone.labcontrol`:
  real delegation in `src/debug`, no-op stub in `src/release`.
- The `EmbeddedTailscaleManager`/`BundledTailnetBridge` relay entry points
  and the `TailnetBridge` interface methods were removed from release
  code; debug builds reach the relay through a debug-only extension
  (`LabTailscaleRelay`).
- The Go side of that relay (`tailscale-bridge/remote_control_listener.go`)
  has the build tag `remotecontrol`. `scripts/build-tailscale-bridge.sh`
  builds two libraries: `tailscale-bridge.aar` without it (release) and
  `tailscale-bridge-lab.aar` with it (debug). A debug build without the lab
  library still works over adb; only the tailnet connection is missing.
- Remote-control strings live in `app/src/debug/res`, not `src/main/res`.
- Do not reference remote classes from main/release callers. Add new lab
  hooks behind the `LabControl` seam (both variants), and keep
  `scripts/check_no_remote_control.py`'s token list in sync by running it
  on a debug build (it must fail there).

## Build it (lab/debug)

Prerequisite, once per checkout (and whenever the Go bridge source
changes):

```bash
bash scripts/build-tailscale-bridge.sh   # app/libs/tailscale-bridge.aar + tailscale-bridge-lab.aar
```

```bash
gradle :app:assembleDebug
gradle :app:testDebugUnitTest
gradle :app:assembleSmsRoleProofDebug :app:testSmsRoleProofDebugUnitTest -PsmsRoleProof=true
gradle :feature-remotecontrol:test
```

## Build a release (no remote control)

```bash
gradle :app:assembleRelease :app:bundleRelease   # add the flags your
# release needs from docs/RELEASING.md (e.g. -PabiSplits=true,
# -PmoonshineEngine -PlinphoneTapNative); they do not re-add remote control.
gradle :app:assembleSmsRoleProofRelease -PsmsRoleProof=true -PsmsProofShip=true
```

F-Droid recipe builds and `-PengineFree` builds are release builds, so
they exclude remote control the same way. Engine-free builds need two
invocations (a bundle build and an abi-splits build in one invocation
fails in AGP):

```bash
gradle :app:bundleRelease -PengineFree
gradle :app:assembleRelease -PengineFree -PabiSplits=true
python3 scripts/check_no_remote_control.py \
  app/build/outputs/apk/release/app-universal-release-unsigned.apk \
  app/build/outputs/bundle/release/app-release.aab
```

## Pair and use it (debug builds only)

Pairing uses `adb run-as`, which only works on debuggable builds — one
more reason release builds cannot offer it.

```bash
python3 scripts/es-remote keygen                      # writes key.json
python3 scripts/es-remote pair                        # adb-provisions the
  # public key into the app's files/remote-control/ and touches "enabled"
python3 scripts/es-remote ping                        # liveness / session status
python3 scripts/es-remote seen                        # current screen snapshot
python3 scripts/es-remote act <ref> tap|text|key [value]
python3 scripts/es-remote --help                      # all commands
```

In the debug app, Settings → Remote control shows the paired-key count and
a switch. The switch is the permission: on means a paired computer is
accepted, also after a restart. `pair` turns it on; turning it off refuses
at once, ends any session and closes the listener. A session is separate.
While one is active a banner is shown. It ends after 5 minutes idle or when
the computer sends `session.stop`, and the switch stays on. Tapping the
banner ends the session and turns the switch off.

Never sign requests for emergency numbers: the app refuses emergency dials
from the lab API.

## Verify a release artifact has none

```bash
python3 scripts/check_no_remote_control.py \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  app/build/outputs/bundle/release/app-release.aab
# Positive control: the same check on a debug APK must FAIL (exit 1):
python3 scripts/check_no_remote_control.py \
  app/build/outputs/apk/debug/app-debug.apk
```

CI runs the guard on the standard, engine-free, F-Droid-smoke and
non-Play SMS release artifacts, plus the debug positive control
(`scripts/check-distribution.sh` and the `apks` job in
`.github/workflows/android-ci.yml`).

Scope note: the guard scans DEX, resources and other archive entries for
the remote-control class/string list in
`scripts/check_no_remote_control.py`. In native libraries it looks for
the Go names of the tailnet listener, so it also fails if a release was
built with the lab bridge.
