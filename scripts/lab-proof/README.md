# scripts/lab-proof - emulator proof drivers for #844 + #845

Self-contained proof drivers for the combined lab APK. They run against an
already-installed debug/lab build on any emulator reachable by `adb`, and they
never install the APK themselves (the signer rules keep installs on the deploy
command).

| File | Purpose |
|---|---|
| `ring-proof.sh` | #844 per-account ring proof: silent / default / custom / missing-file / vibrate-only / isolation |
| `wav-proof.sh` | #845 WAV microphone source + downlink recording proof against the echo test 600 |
| `wav-hardening.sh` | #845 hardening on a PBX bench: CALLS-in-a-row, remote hang-up, cancel while ringing, missing/corrupt WAV, 601 negative |
| `run-all.sh` | one command: ring proof always, WAV proof when `ACCOUNT` is set |
| `sip_lab_registrar.py` | local SIP/TCP registrar + INVITE originator used by the ring proof |
| `sip_lab_registrar.py --self-test` | loopback protocol test of the registrar, no emulator |

## Why a local registrar

The ring proof needs a real incoming SIP call but not a real PBX. Two dummy
accounts are staged with the app's debug SIP fixture (`files/dev_sip_fixture.json`)
pointing at `127.0.0.1:<port>`, and `adb reverse tcp:<port> tcp:<port>` makes
that address reachable from the emulator. The registrar accepts the
REGISTERs, keeps each account's TCP connection, and sends one INVITE at a
time. No credentials, no TLS, no PBX, no second handset.

## Ring proof

```sh
SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh
SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh --apk from-builder/emulator-x86_64.apk
SERIAL=emulator-5598 scripts/lab-proof/ring-proof.sh --transport tcp   # see below
```

Default transport is SIP/UDP to `10.0.2.2` (the emulator's host alias), so no
adb tunnel is involved: the app registers to the local registrar and the
registrar sends the INVITE back to the registration peer. `--transport tcp`
uses `adb reverse` plus `adb forward` to the app's listeners instead.

Live status (2026-12-28): REGISTER works on both transports. Until this date
the INVITE had no empty line before its SDP, so the app never saw a complete
request; with that corrected in a driver the app answered 100/180/200 on the
UDP path (#1297 run). The ring cases below have not been rerun since, and the
481 seen on the TCP registration connection predates the correction.

## Media-loss calls (#1297)

`invite(user, start_media=True)` sends valid PCMU RTP and RTCP to the ports in
the app's answer and counts what comes back (`call.media.rtp_received`).
`call.media.stop_rtp()` stops RTP while RTCP goes on, `stop_media(call)` stops
both with the SIP dialog up, and `bye(call)` ends the call from the far side.
On an emulator the answered address is usually not reachable from the host:
add a console UDP redirection for the ports in `call.answer`, then
`call.media.send_to("127.0.0.1", rtp, rtcp)`; offer a reachable address with
`media_host=`.

What it does:

1. Preflight: adb, installed package, `run-as` (a debuggable lab build), ringer
   set to normal, `adb reverse`.
2. Stages fixture account A, launches the app, waits for REGISTER, learns A's
   persisted UUID from its first `ring_decision` line.
3. Stages fixture account B the same way (the fixture import only adds).
4. Sets A to `silent` and B to `default` through
   `LAB_SET_RING_MODE`, checking the `LAB_GET_RING_MODE` readback.
5. Sends one incoming INVITE per case and asserts on the app's own
   `EvenStevenRing` lines:

| Case | Asserted |
|---|---|
| A silent | `mode=SILENT`, `tone_started=false`, `vibrate=false` |
| B default | `tone_started=true`, `tone!=none`, `fallback=false` |
| B custom tone | `tone=file:<picked name>`, `fallback=false` |
| B missing file | `fallback=true`, still `tone_started=true` (never silence) |
| A vibrate-only | `tone_started=false` (negative) |
| B rings while A silent | per-account isolation |

Every check prints `PASS`/`FAIL`; the last line is `RING PROOF: PASS|FAIL n/m`.
The app logs `tone_started` instead of a literal `player_started`: the
`IncomingRingController` sets it only when the MediaPlayer actually started,
and logs `ring_tone_failed` when it did not (the driver fails on that too).

Notes: the two fixture accounts stay in the app's account store (the fixture
path is add-only); they are dummy loopback accounts and the import is
idempotent by username/domain. Ring settings are restored to `default` unless
`--keep` is given.

## WAV proof

```sh
SERIAL=emulator-5598 ACCOUNT=<account-uuid-or-username> scripts/lab-proof/wav-proof.sh
```

It reuses `scripts/lab-wav-verify.sh` (`push`, `set`, `pull`, `correlate`):
arms the source WAV for one account, places the outgoing call to the echo
test 600, waits for `lab_audio_src ... dialed=600 ... active=true`, hangs up,
pulls the downlink WAV and requires the envelope correlation to be at least
0.5. If the armed account is not the line that dials (or the call never
connects) it fails with that exact reason; it never dials anything but 600.

## WAV hardening

```sh
SERIAL=emulator-5598 ACCOUNT=<sip-account> EMU_VM=171 \
  scripts/lab-proof/wav-hardening.sh all
```

Assumes the lab APK is installed and one real SIP account is provisioned and
selected as the outgoing line. `EMU_VM` drives adb through `seatssh` when the
emulator lives on another VM (and lets the remote-hangup case use a local
`es-pbx`). Cases: `CALLS` full lab cycles with crash-buffer checks, remote
hang-up mid-recording, cancel while ringing, missing source WAV, corrupt WAV,
and a 601 negative. Each prints `PASS|FAIL|SKIP <case> :: <facts>` and the
`BOARD ...` lines to paste. Never installs anything.

## Combined

```sh
SERIAL=emulator-5598 ACCOUNT=<account> scripts/lab-proof/run-all.sh
```

Phase B (after the integrator merges workers 1-4) is this one command with the
combined APK installed on a free emulator.
