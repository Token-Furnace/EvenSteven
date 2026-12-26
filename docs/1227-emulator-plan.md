# Issue #1227 — emulator plan: 45 s and 6 min network cuts

Status: **plan/script written, not executed in this environment**. This
machine has no `adb`, emulator, Android SDK, or network access to a lab PBX
(see `FINDINGS.md` for the missing pieces). Do not treat a green result here
as device-verified.

The goal: during a live call to a lab extension, cut the device/emulator
network for 45 s and for 6 min, reconnect, and verify on the PBX that the far
leg ends within **10 s of the app's re-registration**. The 6 min case is the
regression for a short in-memory retry window (the current patch uses 90 s),
so it is expected to fail until the production window/cancellation/persistence
gaps are fixed.

## Safety and data rules

- Run only on a lab emulator/device and a lab PBX/extension. No production
  numbers, addresses, or private data. The script uses `LAB_EXT`, `ACCOUNT_ID`,
  `PBX_*` variables; fill them in locally and do not commit real values.
- The network cut is applied to the selected device/emulator only
  (`adb -s "$DEVICE" ...`). Do **not** change the host firewall, host network,
  or any machine service for this test. If ADB is lost, recover the device
  (emulator console/restart) rather than changing host networking.
- Restore the network before cleanup. Stop logcat/PBX polling when done.
- The script defaults to plan mode (`--plan`/no args) and prints the plan.
  `--run` executes only with the required environment variables.

## Prerequisites

1. Lab emulator/device with the EvenSteven lab build installed and the SIP
   account configured. The account must be registered before the call.
2. Lab PBX reachable from the device, with CLI access to:
   - check whether the lab account is registered;
   - list channels/calls and identify the far leg for the test call.
3. Logcat access for the app. The coordinator's 1 s media sampler logs
   `sip_media_sample state=ESTABLISHED` on logcat tag `EvenStevenSip` (see
   `engine-linphone`/`UnifiedCallCoordinator` sampling code). If your build
   changes the tag/line, set an equivalent wait in the script.
4. A second optional call/account for the "second call active" variant, and a
   way to force-stop/relaunch the app for the restart variant.

Suggested environment for `--run` (Asterisk examples; adapt to the lab PBX):

```sh
export DEVICE=emulator-5554
export LAB_EXT='<lab-extension>'
export ACCOUNT_ID='<lab-account-id>'
export TRANSPORT=wifi            # or cellular
export PBX_REG_CMD='asterisk -rx "pbx show registrations" | grep -q "<account>"'
export PBX_CHANNEL_CMD='asterisk -rx "pbx show channels"'
export PBX_PATTERN='<lab-call-far-leg-regex>'
./scripts/emulator_1227_plan.sh --run
```

`PBX_REG_CMD` must exit 0 only when the **lab account** is registered.
`PBX_CHANNEL_CMD` output must contain a line matching `PBX_PATTERN` while the
far leg is up. If the PBX has no CLI, use its API/UI and set the commands to
the equivalent checks; the timing logic is the same.

## Exact steps — Case A: 45 s cut

1. Start the call from the app to `LAB_EXT`. Wait until the in-call screen is
   active and logcat shows `sip_media_sample state=ESTABLISHED` (the media
   sampler is running).
2. Confirm on the PBX that the far leg is present (record the channel/leg
   identity and the current time).
3. Cut only the device/emulator network:
   - Wi-Fi: `adb -s "$DEVICE" shell svc wifi disable`
   - Cellular: `adb -s "$DEVICE" shell svc data disable`
   Wait 2 s. Verify the interface is down (`dumpsys wifi` / `dumpsys telephony
  .registry` or the equivalent). The script does this in `cut_network`.
4. Wait 45 s with the call in progress. Expected app behavior: after the
   media interruption/confirmation window, the app ends the call locally and,
   if the transport is already down, finishes locally and owes a BYE; if the
   transport is still alive, it sends the BYE immediately. Either way, a BYE
   must be owed/sent.
5. Restore only the device/emulator network:
   - Wi-Fi: `adb -s "$DEVICE" shell svc wifi enable`
   - Cellular: `adb -s "$DEVICE" shell svc data enable`
6. Wait for the app to re-register. The script polls `PBX_REG_CMD` until it
   exits 0 (default timeout 120 s).
7. On the PBX, poll the far leg every second. Record `T_registered` (when the
   registration check first passes) and `T_far_gone` (when the far leg is
   absent). PASS if `T_far_gone - T_registered <= 10 s` and there is app-side
   BYE evidence (app log line such as the retry/BYE, a BYE on the wire, or a
   PBX channel teardown attributable to the app). If the far leg is still
   present after 30 s, FAIL.

## Exact steps — Case B: 6 min cut (regression)

Repeat Case A with a 360 s outage. The app must still owe/send the BYE after
the 6-minute outage and the PBX far leg must end within 10 s of
re-registration. The current patch's 90 s `PendingByeTracker.WINDOW_MS`
expires the debt before the reconnect, so this case is expected to FAIL on
that patch. A fixed window >= 10 min (and persistence if the app was
restarted) is required for PASS.

## Pass/fail criteria

| Check | PASS | FAIL |
|---|---|---|
| Call active before cut | App logs `state=ESTABLISHED`; PBX far leg present | No active call/far leg; test invalid |
| 45 s case | Far leg gone <= 10 s after re-registration; app BYE evidence | Far leg present > 30 s, or > 10 s, or no BYE evidence |
| 6 min case | Same as 45 s | Far leg persists after 90 s/6 min because the debt expired; > 10 s after registration |
| Attribution | PBX/app logs show a BYE or app-initiated teardown | Far leg ends only after the PBX's own idle timeout with no app BYE; note as FAIL for #1227 |
| Second call variant | Owed first leg ends; second active leg remains | Second leg also ended/retried |
| Recovery-before-BYE variant | Call continues, no BYE sent, far leg remains | App sends a stale BYE or ends the call |
| User hangup offline variant | After restore/re-register, BYE sent; far leg gone <= 10 s | No BYE/far leg persists |
| App restart variant | After relaunch/re-register, pending BYE sent; far leg gone <= 10 s | Pending BYE lost with the process; far leg persists |

Record: `T_cut`, `T_restore`, `T_registered`, `T_far_gone`, delta, app log
lines (media state, deferred BYE, retry/BYE), PBX registration/channel output
before/after, and whether the far leg ended by app BYE or PBX timeout.

## Optional variants for the other six scenarios

The unit tests cover these; the emulator plan can add them when time permits.

- **Second call active**: start a second call before/after the cut. On
  re-registration, only the owed first leg should get the BYE; the second
  leg must remain up. FAIL if the second leg is ended or the retry targets it.
- **Call recovered before the BYE**: cut for ~5 s and restore before the app
  confirms loss. The call should continue and no BYE should be sent; the far
  leg remains. FAIL if a stale BYE is sent or the call is ended.
- **User hangs up while offline**: with the network cut, tap End in the app.
  Restore/re-register. The BYE must still be sent and the far leg must end
  <= 10 s after registration. The current patch records only media loss, not
  local hangup, so this is expected to fail until the local-end path records
  the owed BYE.
- **App restarted while the BYE is owed**: after the deferral/offline end,
  force-stop and relaunch the app, then restore/re-register. The pending BYE
  must survive the process restart and be sent; the far leg must end <= 10 s
  after registration. The current in-memory tracker does not survive this;
  it is expected to fail until persistence is added.

## Troubleshooting

- No `state=ESTABLISHED` line: confirm the app build/log tag, the call is
  answered/connected, and logcat is not cleared. Start logcat before the call
  if the sampler line has rotated.
- `PBX_REG_CMD` never passes: check the account/SIP transport, the PBX
  registration view, and that the device actually reconnected (not just the
  emulator network). A REGISTER refresh is not a new registration; the test
  is about the app's re-registration after the outage.
- Far leg pattern matches multiple channels: narrow `PBX_PATTERN` to the test
  call/leg; record the channel identity before the cut.
- Far leg disappears before the app BYE: the PBX may have its own timeout or
  the far end may have hung up. Check the PBX teardown cause/pcap; #1227
  requires the app to owe/send the BYE, so a PBX-only timeout is not a pass.
- ADB drops after `svc wifi disable`: use the emulator console or restart the
  emulator; do not change host networking.

## Not run here

This environment has no `adb`/emulator/Android SDK and no lab PBX, so the
script was not executed and the 10 s/PBX behavior is not device-verified.
The script is a plan/regression harness for a lab run; the unit tests and the
session-timer analysis cover the deterministic parts.