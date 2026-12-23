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

`swaps.py` refuses to start when either phone is already in a call, and hangs up only the calls it started. It stops when call
audio is linked to anything but its recorder or a null sink you name; that check runs after each switch, so for up to 4 s
a new link could already be audible. Cleaning up continues when one step fails, and says what was left.

## One voice link at a time

The tool closes the old link, waits until it is gone, and only then opens the new one. It refuses to start when two are up.
From reading Linux `drivers/bluetooth/btusb.c` (not tried): dropping one of two voice links sets the USB audio channel to
zero bandwidth, so the surviving phone goes silent while it still looks connected.
A link that is up proves nothing by itself, so the tool reports success only after it hears sound from the phone.

## Measured on 23 December 2026

S20 (Android 13) and S25, SIP calls to a lab PBX, app command, 64 switches in 4 runs, debug builds with #1009 and #988:

| Headset goes to | Switches | Link moved, min / median / max ms | Sound first heard, min / median / max ms | Silence afterwards |
|---|---|---|---|---|
| S25 | 32 | 272 / 341 / 446 | 702 / 854 / 1012 | 0 |
| S20 | 32 | 207 / 257 / 377 | 534 / 1536 / 2604 | 11 |

Times start when the losing phone is told to release. "Heard" includes the start of the recorder, so it is an upper limit.
There was never more than one voice link. Microphone, 20 of these switches with a speech probe: right in 10 of 10 on the S25
and 7 of 10 on the S20. Those figures come from the lab copy of these scripts. This generalised copy has passed its offline
tests but has not been run on phones yet.

## Known problem: silence on the S20

In 11 of 32 returns to the S20 the sound stopped for 0.5-1.0 s in total and then came back by itself. Each time, about 36
AAudio player disconnects came before it, starting when the headset left the S20. Switching from the laptop alone shows
the same disconnects. The cause is not proven; #1010 and #1009 are working on it.

## Not tested

SIM calls, a real headset, more than two phones, other phone models.
