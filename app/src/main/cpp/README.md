# Native helpers of the Linphone engine (#834)

`CMakeLists.txt` builds two libraries, never in `-PengineFree` builds:

- `evensteven_codecs` (`codec_guard.c`, `video_feedback.c`), in every other build, F-Droid
  included: opens Linphone's video codecs by name so that video never runs on
  the CPU (codec_guard.c) and provides video feedback for key frame recovery
  (video_feedback.c, #819). It overrides the create, configure,
  start, stop, reset, dequeue and delete `AMediaCodec_*` wrappers of
  `libmediastreamer2.so`, so it must be loaded before the Linphone SDK. If it
  does not load, video stays off. On an SDK bump, check that the symbols in
  `nativeInstall` still exist.
  It also holds `keep_connection.c` (#1712), which replaces
  `belle_sip_channel_check_dns_reusability` of `liblinphone.so`: an open TLS or
  TCP connection stays in use when the DNS answer changes. On an SDK bump, run
  `tests/keep_connection_probe.sh`.
- `evensteven_tap`, in the same builds except F-Droid, described below.

## evensteven_tap - Linphone PCM tap

Gives the live captions the call audio, so it is in every build that has them:
all except `-PengineFree` and F-Droid (`-PfdroidWithoutAmr=true`). The Kotlin side is `app/src/engineFull/java/org/evensteven/phone/sip/Linphone*`.
Design: DESIGN-A section 5 (lane sipcaptions, EvenSteven #834), summary in
`LINPHONE-TAP-NOTES.md` at the repo root of that lane.

| File | Purpose |
|---|---|
| `ms_abi.h` | Minimal mediastreamer2/ortp ABI shim transcribed from the pinned SDK headers. |
| `pcm_tap_ring.h` (shared, in `engine-baresip/src/main/cpp/`) | SPSC sample ring used between the audio thread and the JNI drain thread - the same header and host test as the baresip shim, not a copy. |
| `evensteven_tap.c` | The `EvenStevenTap` MSFilterDesc: taps pin 1 (NEAR) and pin 0 (FAR), chains the stock `MSWebRTCAEC`. |
| `tap_jni.c` | JNI bridge: dlopen/dlsym the SDK, register the filter, pointer-tag a call to its filter instance, drain/control. |
| `tests/video_stream_offsets_probe.c` | Host probe for the offsets in `video_feedback.c` (not built). |
| `tests/audio_stream_offsets_probe.c` | Host probe that re-derives the AudioStream offsets (not built). |

### video_feedback.c relocation

As of PR #819, `video_feedback.c` has moved from `evensteven_tap` to `evensteven_codecs`
(it is now compiled in every engine build, F-Droid included).
The video key-frame feedback JNI exports live in `libevensteven_codecs.so` and are
used by `LinphoneTapNative` (which loads `evensteven_codecs` before attempting to
load `evensteven_tap`).

Build on a builder:

```sh
es-ship run -- gradle :app:assembleDebug
```

Host-side ring test (no NDK needed; the shared test lives with the shared
header, `engine-baresip/src/test/cpp/test_pcm_tap_ring.c`):

```sh
cc -O2 -pthread -o /tmp/test_pcm_tap_ring engine-baresip/src/test/cpp/test_pcm_tap_ring.c
/tmp/test_pcm_tap_ring
```

## ABI safety

The Linphone SDK AAR ships `.so` files but no headers, so `ms_abi.h` carries the
exact layout of the few structs we touch, and `tap_jni.c` reads `AudioStream`
fields at offsets derived from the pinned SDK headers. Both are pinned to
`linphone = "5.5.52"` (`gradle/libs.versions.toml`):

- re-run `tests/audio_stream_offsets_probe.c` against a Linphone SDK source
  tree and compare with the constants in `tap_jni.c` on any SDK bump;
- `ms_abi.h` structs are validated at runtime: registration self-checks that
  the factory resolves our desc by name, and binding checks the stream's
  factory pointer and matches `stream->ec` against our filter registry before
  any dereference. A layout drift disables the tap, it does not crash.

## Default-off

At runtime the factory
echo-canceller name is only changed while the tap is enabled; disabling
restores the previous name (never null; the SDK default is `MSWebRTCAEC`).

If the tap library is missing or does not load, live captions are unavailable;
video feedback still works (from `evensteven_codecs`).