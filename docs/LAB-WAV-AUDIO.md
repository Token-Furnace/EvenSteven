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
- The SDK file player always loops (the start path sets a 500 ms loop
  pause). `loop=true` keeps that. `loop=false` is implemented by swapping in
  a generated short silent WAV after the source's own duration; an
  unreadable duration (non-WAV) keeps looping and logs that.
- Only PCM WAV is a usable source (`msfileplayer.c` reads WAV; anything else
  is treated as raw PCM). Recordings are WAV (`msfilerec.c` writes a WAV
  header when the name ends in `.wav`).
- The mode is process-global (`Core.useFiles`), so run one lab call at a
  time. It is applied when the call starts and reverted when it ends.

The baresip engine is untouched: it does not consult the lab registry and has
no file-audio port operation, so it keeps its normal audio path (baresip
could do this later with its `aufile` module as `ausrc`, the mechanism the
PBX echo script already uses).

## Gating

Four independent gates, all fail-closed:

1. **Debug build only.** The adb receiver is declared only in
   `app/src/debug/AndroidManifest.xml`, and both the receiver and the engine
   re-check `BuildConfig.DEBUG`.
2. **Per-account allowlist.** Nothing happens unless an adb command names a
   currently provisioned SIP account (exact account UUID, or its unique SIP
   username). There is no global "on" switch.
3. **SIM calls can never match.** Cellular calls have `cell_...` ids and
   never reach a SIP engine; the selector gate also refuses ids that are not
   provisioned SIP accounts.
4. **Paths confined to the app files dir.** Both paths are canonicalized and
   must be strictly inside `filesDir`: `..` traversal, symlinks escaping the
   root and sibling prefixes (`files-evil`) are rejected. Source must exist
   and be `.wav`; the record path must be `.wav` and differ from the source.

## adb usage

```sh
# push a source WAV into app storage (debug build: run-as works)
adb push tone.wav /data/local/tmp/tone.wav
adb shell run-as org.evensteven.phone mkdir -p files/lab-audio
adb shell run-as org.evensteven.phone cp /data/local/tmp/tone.wav files/lab-audio/tone.wav

# configure it for one SIP account (UUID or unique SIP username)
adb shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
  --es account_id "<account-uuid-or-username>" \
  --es src_path /data/user/0/org.evensteven.phone/files/lab-audio/tone.wav \
  --ez loop true \
  --es record_path /data/user/0/org.evensteven.phone/files/lab-audio/downlink.wav

# watch the ack + engine lines
adb logcat -s EvenStevenLabAudio EvenStevenSip

# after the call: pull the downlink recording (written on call teardown)
adb exec-out run-as org.evensteven.phone cat files/lab-audio/downlink.wav > downlink.wav

# remove the configuration
adb shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO
```

`scripts/lab-wav-verify.sh` wraps these (`push`, `set`, `clear`, `pull`,
`log`) and scores the recording against the source (`correlate`, envelope
cross-correlation, lag in ms).

The configuration lives in memory only: set it after the app starts, before
placing/answering the call. Pull the recording after hangup so the WAV header
is finalized.

## Verification

Proven in this change:

- `org.evensteven.phone.lab.*` unit tests: debug-only refusal, unknown/
  ambiguous account refusal, SIM id refusal, non-configured account isolation,
  path traversal / sibling prefix / symlink escape / missing file / bad
  extension / record-path refusals, canonicalization, WAV duration parsing and
  the generated silence file.

Not yet proven (needs the S20 or an emulator with the debug APK):

- a real SIP call where the far end hears the WAV,
- the recorded downlink correlating with the source through the echo test,
- transcription of the recording (depends on #834).
