# Remote control (lab builds only, `-PremoteControl`)

Remote control is a developer testing feature (#489), not a shipping
feature. It lets a paired host computer drive the app on a test phone for
automated/background UI testing: read the current screen (`seen`), tap /
type / press keys (`act`), poll the local event stream (`events.poll`),
check liveness (`ping`/`status`) and place test calls (`dial`, with
emergency numbers refused). The host side is `scripts/es-remote`
(Ed25519-signed requests over an adb-forwarded loopback connection, or a
direct tailnet connection); the API catalog and schemas live in
[`docs/remote-api/`](remote-api/README.md).

**It is off by default in every build type** (owner decision 2026-12-25,
"one single main": one source tree, one build per use). Every default
artifact therefore excludes it entirely — Play bundle/APK, F-Droid
builds, direct-download (`assembleRelease`/`bundleRelease`) builds,
engine-free release builds, the `smsRoleProof` release variant and plain
debug builds ship no remote-control server, session manager, key
store/loader, settings switch or banner. Lab builds turn it on with
`-PremoteControl=true`, which adds the real sources, strings, the
`:feature-remotecontrol` module and the lab Tailscale bridge library to
any build type. The `smsRoleProof` flavor follows the property, not its
build type. A provisioning marker left on a phone by a switch-on build
has no effect in a switch-off build (that code never reads it).

## Why default builds exclude it

Remote control can read and operate the app's screens, including saved
captions/transcripts, for as long as a session is active. That power is
appropriate on a lab phone a developer controls; it has no place in an
artifact distributed to end users. The exclusion is at build time
(property-selected source sets and module, below), not a runtime switch:
there is no flag, setting, intent or leftover file that can turn remote
control on in a default build. A switch-on release build can be compiled
for testing, but it must never be published: `-PremoteControl=true` with
`-PsmsProofShip=true` is refused at configuration time, and the release
and Play CI jobs verify absence on the finished artifacts before any
upload.

## How the split works (for contributors)

- One property: `-PremoteControl=true` (bare also on, `=false`/absent off,
  any other value rejected). Lab builds pass it (es-ship flag); default,
  Play, F-Droid and CI ship builds never do.
- Real implementation: `:app` `src/remoteControlOn` (package
  `org.evensteven.phone.remote`) plus the `:feature-remotecontrol`
  module, depended on by `:app` only when the property is on — switch-off
  builds never put that jar on their runtime classpath.
- Shared callers (`EvenStevenApp`, `SipForegroundService`, `MainActivity`,
  in-call screens/sheets, `UnifiedCallCoordinator`) talk only to the
  neutral `LabControl` seam in `org.evensteven.phone.labcontrol`:
  real delegation in `src/remoteControlOn`, no-op stand-in in
  `src/remoteControlOff`. Exactly one tree is on the source path, chosen
  at configuration time (absent-not-excluded, the moonshine idiom).
- The `EmbeddedTailscaleManager`/`BundledTailnetBridge` relay entry points
  and the `TailnetBridge` interface methods were removed from shared
  code; switch-on builds reach the relay through a switch-on extension
  (`LabTailscaleRelay`).
- The Go side of that relay (`tailscale-bridge/remote_control_listener.go`)
  has the build tag `remotecontrol`. `scripts/build-tailscale-bridge.sh`
  builds two libraries: `tailscale-bridge.aar` without it (default) and
  `tailscale-bridge-lab.aar` with it (switch-on). A switch-on build
  without the lab library still works over adb; only the tailnet
  connection is missing.
- Remote-control strings live in `app/src/remoteControlOn/res`, not
  `src/main/res`, so switch-off builds carry none of them.
- Test fixtures (WAV microphone, SIP fixture importer, headset switch,
  death triggers) are unrelated lab tools and stay in the `debug` build
  type (`src/debug`), as before.
- Do not reference remote classes from main callers. Add new lab hooks
  behind the `LabControl` seam (both variants), and keep
  `scripts/check_no_remote_control.py`'s token list in sync by running it
  on a switch-on build (it must fail there).

## Build it (lab, switch on)

Prerequisite, once per checkout (and whenever the Go bridge source
changes):

```bash
bash scripts/build-tailscale-bridge.sh   # app/libs/tailscale-bridge.aar + tailscale-bridge-lab.aar
```

```bash
gradle :app:assembleDebug -PremoteControl=true
gradle :app:testDebugUnitTest -PremoteControl=true
gradle :app:assembleSmsRoleProofDebug :app:testSmsRoleProofDebugUnitTest -PsmsRoleProof=true -PremoteControl=true
gradle :feature-remotecontrol:test
```

## Build a release (no remote control)

Default builds need no flag — the property is off unless `-PremoteControl=true`
is passed:

```bash
gradle :app:assembleRelease :app:bundleRelease   # add the flags your
# release needs from docs/RELEASING.md (e.g. -PabiSplits=true,
# -PmoonshineEngine -PlinphoneTapNative); they do not re-add remote control.
gradle :app:assembleSmsRoleProofRelease -PsmsRoleProof=true -PsmsProofShip=true
```

F-Droid recipe builds and `-PengineFree` builds are default builds, so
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

## Pair and use it (switch-on builds)

Pairing uses `adb run-as`, which only works on debuggable builds — in
practice lab builds are debug-type builds with `-PremoteControl=true`,
one more reason distributed builds cannot offer it.

```bash
python3 scripts/es-remote keygen                      # writes key.json
python3 scripts/es-remote pair                        # adb-provisions the
  # public key into the app's files/remote-control/ and touches "enabled"
python3 scripts/es-remote ping                        # liveness / session status
python3 scripts/es-remote seen                        # current screen snapshot
python3 scripts/es-remote act <ref> tap|text|key [value]
python3 scripts/es-remote --help                      # all commands
```

In the switch-on app, Settings → Remote control shows the paired-key
count and a switch. The switch is the permission: on means a paired
computer is accepted, also after a restart. `pair` turns it on; turning
it off refuses at once, ends any session and closes the listener. A
session is separate. While one is active a banner is shown. It ends
after 5 minutes idle or when the computer sends `session.stop`, and the
switch stays on. Tapping the banner ends the session and turns the
switch off.

Never sign requests for emergency numbers: the app refuses emergency
dials from the lab API.

## Verify a release artifact has none

```bash
python3 scripts/check_no_remote_control.py \
  app/build/outputs/apk/release/app-release-unsigned.apk \
  app/build/outputs/bundle/release/app-release.aab
# Positive control: the same check on a switch-on APK must FAIL (exit 1):
python3 scripts/check_no_remote_control.py \
  app/build/outputs/apk/debug/app-debug.apk   # built with -PremoteControl=true
```

CI runs the guard on every finished release APK/AAB (standard,
captions splits, engine-free, F-Droid-smoke via
`scripts/check-distribution.sh`, and non-Play SMS) before any upload,
and the `remotecontrol-on` job builds and tests the switch-on variant
on every PR, runs the guard both directions (off debug APK passes,
switch-on APK must fail), and compiles the switch-on instrumented
tests.

Scope note: the guard scans DEX, resources and other archive entries for
the remote-control class/string list in
`scripts/check_no_remote_control.py`. In native libraries it looks for
the Go names of the tailnet listener, so it also fails if a default
build was linked with the lab bridge.
