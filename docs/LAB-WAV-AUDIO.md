# Lab WAV microphone source and downlink recording (#845)

Status: **implemented for the Linphone engine in LAB (debug) builds.**
Unit-tested; on-device end-to-end proof (S20 SIP call to the PBX echo test)
is still pending. Nothing here is active in user builds or on normal calls.

## Mechanism

The pinned Linphone SDK (5.4.129) has a real file-audio mode, verified in the
cached AAR rather than assumed:

- `javap` on `linphone-sdk-android-5.4.129`:
  `Core.setUseFiles(boolean)`, `Core.setPlayFile(String)`,
  `Core.setRecordFile(String)`, `Core.getPlayFile()`, `Core.getRecordFile()`.
- The shipped `liblinphone.so` exports
  `Java_org_linphone_core_CoreImpl_setUseFiles`, `..._setPlayFile`,
  `..._setRecordFile` and `linphone_core_set_use_files`,
  `linphone_core_set_play_file`, `linphone_core_set_record_file`.
- liblinphone 5.4.129 source (`linphonecore.c`): `use_files` drops the
  playback/capture/ring soundcards. `audio-stream.cpp` then starts the audio
  stream with `MSResourceFile` for both directions:
  `io.input.file = play_file`, `io.output.file = record_file`.
- mediastreamer (`audiostream.c`): the sending graph starts at
  `soundread` (= `MSFilePlayer` in file mode) and the receiving graph ends at
  `soundwrite` (= `MSFileRec`). The shipped `libmediastreamer2.so` contains
  both `ms_file_player_desc` and `ms_file_rec_desc`.
- There is no file *sound card* to select instead: `Core.setCaptureDevice`
  only resolves an `MSSndCard` (`linphone_core_set_capture_device` ->
  `get_card_from_string_id`) and `AudioDevice.Type` has no file type. The
  supported file path is exactly `use_files` + play/record file.

Consequences, honestly stated:

- The source file **is** the uplink microphone. No acoustic loopback.
- The record file is the **downlink only** (what the far end sends, after
  decode). It is not the mixed call recorder used by `Call.startRecording()`
  (`MS2AudioStream::startRecording` -> `audio_stream_mixed_record_start`,
  which mixes the outbound and received graphs).
- While lab audio is active the local speaker is replaced by the file sink
  and audio-route requests are ignored: this is the SDK's file mode, not a
  bug. The S20 is silent locally during a lab call.

## File-to-file: no local audio, no ringing

Lab WAV mode is **file-to-file**: WAV in, WAV out. No audio may reach a local
output device and the handset must not ring.

- **SDK side (by construction).** `Core.setUseFiles(true)` in liblinphone
  5.4.129 (`linphonecore.c`) forces `captcard = playcard = ringcard = null`
  before the audio stream starts, and `audio-stream.cpp` wires
  `MSResourceFile` for both directions. There is no soundcard to open, and
  the native ringtone is already off (`core.setNativeRingingEnabled(false)`
  in `LinphoneEngine`). Recordings are the downlink WAV only.
- **App side (guards, unit-tested).** The SDK does not own the app's own
  alerting, so `LabAudioPolicy` closes those paths while a lab session is
  armed for an account or a lab-fed call is active:
  - `applyAudioRoute` returns before touching `core.outputAudioDevice` /
    `core.inputAudioDevice`, so every route request (earpiece, headset,
    speaker, Bluetooth) is ignored and no local playback device is selected.
  - Incoming ringing is silenced entirely while the WAV engine owns the
    ring: the #844 `IncomingRingController.setLabWavRingEngineActive` hook
    is driven by the engine-confirmed active state (`ring_lab_wav_engine
    active=...`), and the Nothing glyph/vibration ring is skipped for an
    armed account (`lab_audio_ring_suppressed ... where=glyph`). The
    incoming notification channel is silent by construction (#843), so no
    tone or vibration is possible. The incoming screen and Recents still
    show the call.
  - The custom ringback `MediaPlayer` is not started for a lab-fed outgoing
    call (`where=ringback`).
  - Dial-pad DTMF tones are not played while a lab-fed call is active.

## Outgoing only, PBX echo 600 only

The WAV source applies only to an **outgoing** call whose dialed number is
exactly the PBX echo test, `600`, on an account armed over adb. Every other
call keeps the normal microphone and records nothing:

- Normalization (`LabAudioGate.normalizeEchoTarget`): trim, drop whitespace
  and one leading `+`. So `"600"`, `" 600 "`, `"6 00"` and `"+600"` match;
  `"+1600..."` becomes `"1600..."` and is refused, as are `601`, `6001` and
  an empty dialed string. The engine resolves the SIP target first
  (`SipTarget`), so `tel:600` and `sip:600@host` match through their user
  part while `sip:601@host` does not.
- Incoming calls are never fed from the file: the source is applied only in
  `LinphoneEngine.makeCall`, and `answer` logs
  `lab_audio_refused reason=incoming` for an armed account.
- SIM calls never reach a SIP engine and cannot match.
- A refusal logs `lab_audio_refused reason=...` (only for an armed account or
  an echo dial, so ordinary calls stay quiet) and falls back to the normal
  mic path.
- The SDK file player always loops (the start path sets a 500 ms loop
  pause). `loop=true` keeps that. `loop=false` is implemented by swapping in
  a generated short silent WAV after the source's own duration; an
  unreadable duration (non-WAV) keeps looping and logs that.
- Only PCM WAV is a usable source (`msfileplayer.c` reads WAV; anything else
  is treated as raw PCM). Recordings are WAV (`msfilerec.c` writes a WAV
  header when the name ends in `.wav`).
- The mode is process-global (`Core.useFiles`), so run one lab call at a
  time. It is applied when the call starts and reverted when it ends.
- The apply is ordered (`labAudioSteps`): at call creation only
  `setUseFiles(true)` + `setPlayFile(src)` run. `setRecordFile` waits for
  StreamsRunning, because at INVITE time the call's audio stream exists but
  its `soundwrite` filter does not, and `linphone_core_set_record_file`
  dereferences it (`ms_filter_get_id` <- `audio_stream_record` <-
  `CoreImpl_setRecordFile`: observed SIGSEGV, fixed by the deferral). The
  play file is re-asserted at StreamsRunning (early media can detach it).
  Recording therefore starts at answer, not at INVITE.

The baresip engine is untouched: it does not consult the lab registry and has
no file-audio port operation, so it keeps its normal audio path (baresip
could do this later with its `aufile` module as `ausrc`, the mechanism the
PBX echo script already uses).

## "Debug sink" in the route picker

In a debug build, the audio-route dialog of an outgoing SIP call to `600` has
one more row, **Debug sink (WAV file)**. It starts the same file mode during
the call, without arming the account over adb first; choosing any other route
goes back to the microphone and that route. The `LAB AUDIO · REC` badge shows
while it is active.

- Source: `files/lab-audio/debug-sink-source.wav`, or a generated 440 Hz
  pattern when none was pushed. Recording: `debug-sink-downlink.wav`.
- Files move with `scripts/lab-wav-verify.sh push|pull`, so also over
  `adb connect` on Tailscale. The app opens no socket for this.
- The SDK chooses file or soundcard filters only when it builds an audio
  stream, so each switch is a short hold and resume (two re-INVITEs).
- Linphone only. baresip has no file-audio operation in its port, so the row
  is not offered there.
- **SIM calls: not possible.** Android reserves the call audio sources
  (`VOICE_CALL`, `VOICE_UPLINK`, `VOICE_DOWNLINK`) for system components:
  `CAPTURE_AUDIO_OUTPUT` "is not available to third-party applications"
  (developer.android.com, `MediaRecorder.AudioSource`). Being the default
  phone app does not grant it.

The row lives in `app/src/debug`; `app/src/release` has an empty stub.
`scripts/check_lab_absent.py` fails CI when a release APK or AAB contains lab
audio, and when the debug APK does not (so the check cannot go stale).

## Gating

Four independent gates, all fail-closed:

1. **Debug build only.** The adb receiver is declared only in
   `app/src/debug/AndroidManifest.xml`, and both the receiver and the engine
   re-check `BuildConfig.DEBUG`.
   The sender needs `android.permission.DUMP`: the adb shell holds it, other
   installed apps do not.
2. **Per-account allowlist.** Except for a tap on the debug sink row (above),
   nothing happens unless an adb command names a
   currently provisioned SIP account (exact account UUID, or its unique SIP
   username). There is no global "on" switch.
3. **SIM calls can never match.** Cellular calls have `cell_...` ids and
   never reach a SIP engine; the selector gate also refuses ids that are not
   provisioned SIP accounts.
4. **Paths confined to the app files dir.** Both paths are canonicalized and
   must be strictly inside `filesDir`: `..` traversal, symlinks escaping the
   root and sibling prefixes (`files-evil`) are rejected. Source must exist
   and be `.wav`; the record path must be `.wav` and differ from the source.
5. **Outgoing, PBX echo 600 only.** `LabAudioGate.callRefusal` refuses
   incoming calls and any target whose resolved user is not `600` (including
   `+1600...`); the engine refuses an unarmed account and a second lab-fed
   call. Only `600` after normalization is fed.

## adb usage

```sh
# push a source WAV into app storage (debug build: run-as works)
adb push tone.wav /data/local/tmp/tone.wav
adb shell run-as org.evensteven.phone mkdir -p files/lab-audio
adb shell run-as org.evensteven.phone cp /data/local/tmp/tone.wav files/lab-audio/tone.wav

# configure it for one SIP account (UUID or unique SIP username)
# (Android 16: name the package so the implicit broadcast is delivered)
adb shell am broadcast -n org.evensteven.phone/.lab.LabAudioReceiver -a org.evensteven.phone.LAB_SET_AUDIO \
  --es account_id "<account-uuid-or-username>" \
  --es src_path /data/user/0/org.evensteven.phone/files/lab-audio/tone.wav \
  --ez loop true \
  --es record_path /data/user/0/org.evensteven.phone/files/lab-audio/downlink.wav \
  --es callee 600 \
  --es direction outgoing \
  org.evensteven.phone

# read back what is armed / active / on disk (in-memory configs are lost
# when the app process restarts; the file list survives)
adb shell am broadcast -n org.evensteven.phone/.lab.LabAudioReceiver -a org.evensteven.phone.LAB_GET_AUDIO \
  --es account_id "<account-uuid-or-username>" \
  org.evensteven.phone

# watch the ack + engine lines
adb logcat -s EvenStevenLabAudio EvenStevenSip

# after the call: pull the downlink recording (written on call teardown)
adb exec-out run-as org.evensteven.phone cat files/lab-audio/downlink.wav > downlink.wav

# remove the configuration
adb shell am broadcast -n org.evensteven.phone/.lab.LabAudioReceiver -a org.evensteven.phone.LAB_CLEAR_AUDIO org.evensteven.phone
```

Every command logs exactly one `lab_audio_cmd` line: `set` with the accepted
config (or `accepted=false reason=...`), `clear`, and `get` with
`active=... account=... armed=... files=name:size,...`.

`scripts/lab-wav-verify.sh` wraps these and is the one tool for the flow:

```sh
# full cycle: generate -> push -> arm -> dial 600 -> hang up -> pull -> clear -> score
SERIAL=... scripts/lab-wav-verify.sh run <account> --dial
# same, print every command and touch no device
scripts/lab-wav-verify.sh run <account> --dial --dry-run
# arm only (place the call yourself), then pull/clear/score
SERIAL=... scripts/lab-wav-verify.sh run <account>
SERIAL=... scripts/lab-wav-verify.sh get <account>     # readback
SERIAL=... scripts/lab-wav-verify.sh log
# pure-python scoring, no device
scripts/lab-wav-verify.sh generate /tmp/tone.wav --seconds 3
scripts/lab-wav-verify.sh score tone.wav downlink.wav --threshold 0.5
scripts/lab-wav-verify.sh selftest
```

`run` is dry-run safe (no adb call at all with `--dry-run`), uses `run-as`
so it works on an emulator with the debug build, clears lab audio on any
exit path once it has armed it, and keeps the source WAV when it arms
without dialing. `--dial` uses `ACTION_CALL` (`tel:<number>`) with the
app package and `category.DEFAULT` (Android 16 does not deliver the
action-only implicit intent), which routes through the app's
`CallIntentActivity` when EvenSteven is the selected line; `--dial-cmd CMD`
exists for anything the emulator console or a scripted setup needs instead
(`adb emu gsm call` is *incoming*, which the echo rule below forbids for
lab audio).

## Echo-test rule (Steve's decision)

Lab audio is only armed for an **outgoing** call to the PBX echo test
**600**. The receiver enforces what an adb command makes determinable at set
time: a declared `callee` that is not `600` (normalized from `600`,
`tel:600`, `sip:600@host;...`) is refused as `NOT_ECHO_600`, and a declared
`direction` other than `outgoing` is refused as `NOT_OUTGOING`. When the
extras are omitted the receiver cannot know the future call, so it accepts
and logs `callee=unspecified`.

Call-time enforcement is the engine's, and it is in place:
`LinphoneEngine.labAudioBegin` checks every starting call with
`LabAudioGate.callRefusal` on the resolved SIP user part. An incoming call
is refused (`lab_audio_refused reason=incoming`) and keeps the normal
microphone and speaker; an outgoing call to anything but the echo test is
refused (`reason=target_not_echo`) and records nothing. Matching forms are
`600`, `" 600 "`, `"6 00"`, `"+600"`, `tel:600` and `sip:600@host`; `+1600...`
normalizes to `1600...` and is refused.

## Scoring

`scripts/lab-score.py` (standard library only; `lab-wav-verify.sh`
delegates to it) does three jobs:

1. **generate**: a deterministic voice-like pattern (syllable bursts with
   moving pitch/formants and pauses). Same seed, same WAV.
2. **correlate SRC REC**: RMS envelope in 10 ms windows, Pearson
   cross-correlation maximized over lag in ±2 s (default), so PBX/codec
   delay does not matter. Because windows are in milliseconds, a 48 kHz
   recording can be scored against an 8 kHz source (no resampling needed).
   Prints `correlation=... lag_ms=+N threshold=... PASS|FAIL`; positive lag
   means the recording lags the source. The threshold is adjustable:
   a true echo of the source scores ~0.9-1.0, while 0.5-0.8 is
   **inconclusive** for speech-like material (two independent synthetic
   voices can reach ~0.8 from syllable rhythm alone; envelope correlation
   alone cannot prove content identity).
3. **transcribe REC**: Parakeet hook plus a word diff against the script
   text (`--script FILE` or `--script-text`). The command receives the WAV
   path substituted for `{input}` (or appended) and must print the
   transcript on stdout: `--parakeet-cmd CMD`, else `PARAKEET_CMD`, else
   `parakeet` on `PATH`. With none available it prints **NOT-RUN** with the
   exact command to use later and exits 3; it never invents a transcript.
   An existing transcript can be graded with `--transcript FILE`.

**Parakeet availability (verified 2026-12-21 on mobileTux and builder VM176):**
NOT AVAILABLE. No `parakeet` binary on `PATH` or in `~/.local/bin` on either
host, no Parakeet/NeMo ASR package, and nothing under
`~/development/android-worker-lab` (the only transcription helper there is
`transcriptgrade.py`, a WER grader). #834 is the transcription lane; until it
delivers a runnable command the hook stays NOT-RUN. `openai-whisper` happens
to be installed on mobileTux but is a different model, so it is deliberately
not substituted.

`selftest` builds synthetic WAVs in a temp dir and checks the metric end to
end: identical -> PASS at lag 0 (~1.0), 1.5 s delayed + attenuated ->
PASS at +1500 ms, unrelated audible AM noise -> FAIL. Run it after any
scoring change.

The configuration lives in memory only: set it after the app starts, then
place the OUTGOING call to `600` (the PBX echo test) from the armed account.
Do not call anything else in lab mode. Pull the recording after hangup so the
WAV header is finalized.

While a lab-fed call is active, an incoming call cannot ring: the #844 ring
controller is latched off (`ring_lab_wav_engine active=true`), the incoming
notification channel is silent by construction, and on a Nothing device the
glyph ring is skipped for an armed account (`lab_audio_ring_suppressed ...
where=glyph`). The incoming screen and Recents still show the call. Expected
engine lines: `lab_audio_src echo=true ... active=true` on the fed call,
`lab_audio_src resync ... record=... active=true` at answer, and
`lab_audio_refused reason=target_not_echo` when dialing anything else.

## Verification

Proven in this change:

- `org.evensteven.phone.lab.*` unit tests: debug-only refusal, unknown/
  ambiguous account refusal, SIM id refusal, non-configured account isolation,
  path traversal / sibling prefix / symlink escape / missing file / bad
  extension / record-path refusals, canonicalization, WAV duration parsing and
  the generated silence file.
- `LabAudioGateTest`: the call-eligibility matrix: echo normalization
  (`600`, `" 600 "`, `"6 00"`, `+600` accepted; `601`, `6000`, `600;1`,
  `+1600`, `600@pbx`, empty refused), incoming refused, missing target
  refused.
- `LabAudioPolicyTest`: the app-level guards: ring suppression only for an
  armed account, local playback closed and route requests ignored only while
  a lab-fed call is active.
- `LabAudioRegistryTest`: armed state covers a configured session and an
  active lab call, and nothing else.
- `scripts/lab-score.py selftest` (harness metric, synthetic WAVs): identical
  envelope -> PASS 1.000 at lag 0, 1.5 s delayed + attenuated -> PASS at
  +1500 ms, unrelated audible AM noise -> FAIL. The receiver's new
  `callee`/`direction` refusals and `LAB_GET_AUDIO` readback are compiled by
  `:app:compileDebugKotlin`; they have no device-free test (BroadcastReceiver
  + app process).

Not yet proven (needs the S20 or an emulator with the debug APK):

- a real SIP call where the far end hears the WAV,
- the recorded downlink correlating with the source through the echo test,
- transcription of the recording: the Parakeet hook exists but is NOT-RUN
  (no parakeet command on mobileTux; #834 owns the transcription lane).
