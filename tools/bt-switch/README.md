# Bluetooth headset switch between two phones (lab tool)

**Lab use only. Nothing here is part of a release.** Refs #831.

A Linux laptop plays the headset for two phones that are both in a call. One command moves the headset's voice link (SCO)
from one phone to the other. `swaps.py` repeats that and checks who is really heard. The phone side is the debug-only
receiver `HeadsetSwitchReceiver` in `app/src/debug`.

## Setup

- Laptop: PipeWire with WirePlumber and its `org.pipewire.Telephony` D-Bus service, BlueZ, `hcitool`, `busctl`, `pactl`,
  `pw-record`, `pw-play`, `adb`, Python 3.
- Pair both phones with the laptop and connect them so that the laptop is their headset.
- Phones: a debug build with `HeadsetSwitchReceiver`, unlocked, connected to adb.
- Describe the two phones in the environment (made-up values here). Never commit real addresses.

```
export ES_SWITCH_PHONES="s20=02:00:00:00:00:20,SERIAL1 s25=02:00:00:00:00:25,SERIAL2"
```

Your sound server may play a phone's call on the laptop speakers by itself. Turn that off first.

## Commands

```
python3 es_audio_switch.py switch status
python3 es_audio_switch.py switch s25                # EvenSteven's debug command moves the audio
python3 es_audio_switch.py switch s25 --via laptop   # the laptop closes and opens the link
python3 es_audio_switch.py switch none
python3 swaps.py 20 OUTDIR --probe SPEECH.wav        # both phones in a lab PBX call, 20 switches, scored
python3 -m unittest discover                         # offline tests, no phone needed
```

`swaps.py` also needs `ES_SWAP_CALLS` and `ES_SWAP_PBX`; the top of the file describes them. Use your own lab PBX, never a
public number. `SPEECH.wav` is a 16 kHz mono recording of someone talking (4 s are used); none is included. Tones do not
work as a microphone test: the S25 removes them as noise.

`swaps.py` refuses to start when either phone is already in a call, and hangs up a call only when Telecom
shows it was placed since the tap and the PBX leg dialled our number. A call it cannot identify is left up and reported, so
look at the phone then. It stops when call
audio is linked to anything but its recorder or a null sink you name; that check runs after each switch, so for up to 4 s
a new link could already be audible. Cleaning up continues when one step fails, and says what was left.

## One voice link at a time

The tool closes the old link, waits until it is gone, and only then opens the new one. It refuses to start when two are up.
From reading Linux `drivers/bluetooth/btusb.c` (not tried): dropping one of two voice links sets the USB audio channel to
zero bandwidth, so the surviving phone goes silent while it still looks connected.
A link that is up proves nothing by itself, so the tool reports success only after it hears sound from the phone.

## Measured on 23 December 2026

S20 (Android 13) and S25, SIP calls to a lab PBX, app command, `swaps.py` before it matched PBX legs by the dialled number. The S25 build stayed the same; the
S20 ran one build without and one with the #831 route change (the call's player leaves the headset before the link is
released, and on return waits until Android confirms the link).

| S20 build | Switches | Right call heard | S20 returns with silence | Microphone right |
|---|---|---|---|---|
| without the change | 20 | 20 | 4 of 10 | 15 |
| with the change | 40 | 40 | 0 of 20 | 39 |

"Right call" needs one loud 0.1 s window, so read it together with the silence column (0.2 s or more in the 2.2 s
recording). The S25 had no silence in either build. All six microphone misses were on the S20.

| With the change, headset goes to | Switches | Link moved, min / median / max ms | Sound first heard, min / median / max ms |
|---|---|---|---|
| S25 | 20 | 744 / 841 / 1002 | 1201 / 1375 / 1569 |
| S20 | 20 | 226 / 276 / 355 | 1714 / 1852 / 1997 |

Times start when the losing phone is told to release. "Heard" includes the start of the recorder, so it is an upper limit.
Without the change the S25 was heard after 714 to 994 ms: the S20 now keeps the link about 0.55 s longer when it leaves.

The scorer accepts tones within about 70 Hz of 500 Hz and 100 Hz of 1000 Hz, because the S20 skips a little sound while it
catches up. On 40 saved recordings of earlier app switches the previous exact-frequency scorer counted 36 right calls and
this one 40; the four extra are S20 recordings whose power is at least 87 % in those bands. The speech call never exceeds 1 %.

## Known problem: silence on the S20 without the #831 change

The route change is not part of this tool and may not be in your build yet. Without it, about 36 AAudio player disconnects
come before each silent return, starting when the headset leaves the S20. With it there were 2 or 3 and no silence.

## Not tested

SIM calls, a real headset, more than two phones, other phone models.
