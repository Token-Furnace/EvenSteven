# Native helpers of the Linphone engine (#834)

`CMakeLists.txt` builds two libraries, never in `-PengineFree` builds:

- `evensteven_codecs` (`codec_guard.c`), in every other build, F-Droid
  included: opens Linphone's video codecs by name so that video never runs on
  the CPU. It overrides the create, configure,
  start, stop, reset, dequeue and delete `AMediaCodec_*` wrappers of
  `libmediastreamer2.so`, so it must be loaded before the Linphone SDK. If it
  does not load, video stays off. On an SDK bump, check that the symbols in
  `nativeInstall` still exist.
- `evensteven_tap`, optional, described below.

## evensteven_tap - Linphone PCM tap

Optional native payload of the Linphone engine (engineFull only), built by
Gradle only when `-PlinphoneTapNative` is set and `-PengineFree` is not. The
Kotlin side is `app/src/engineFull/java/org/evensteven/phone/sip/LinphoneTap*`.
Design: DESIGN-A section 5 (lane sipcaptions, EvenSteven #834), summary in
`LINPHONE-TAP-NOTES.md` at the repo root of that lane.

| File | Purpose |
|---|---|
| `ms_abi.h` | Minimal mediastreamer2/ortp ABI shim transcribed from the pinned SDK headers. |
| `pcm_tap_ring.h` (shared, in `engine-baresip/src/main/cpp/`) | SPSC sample ring used between the audio thread and the JNI drain thread - the same header and host test as the baresip shim, not a copy. |
| `evensteven_tap.c` | The `EvenStevenTap` MSFilterDesc: taps pin 1 (NEAR) and pin 0 (FAR), chains the stock `MSWebRTCAEC`. |
| `tap_jni.c` | JNI bridge: dlopen/dlsym the SDK, register the filter, pointer-tag a call to its filter instance, drain/control. |
| `video_feedback.c` | #819: adds an RTCP PLI to the SDK's SIP INFO when a video picture is lost and the peer negotiated no RTCP feedback; own key frame on request. |
| `tests/video_stream_offsets_probe.c` | Host probe for the offsets in `video_feedback.c` (not built). |
| `tests/audio_stream_offsets_probe.c` | Host probe that re-derives the AudioStream offsets (not built). |

Build on a builder with the tap enabled:

```sh
es-ship run -- gradle :app:assembleDebug -PlinphoneTapNative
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
`linphone = "5.4.129"` (`gradle/libs.versions.toml`):

- re-run `tests/audio_stream_offsets_probe.c` against a Linphone SDK source
  tree and compare with the constants in `tap_jni.c` on any SDK bump;
- `ms_abi.h` structs are validated at runtime: registration self-checks that
  the factory resolves our desc by name, and binding checks the stream's
  factory pointer and matches `stream->ec` against our filter registry before
  any dereference. A layout drift disables the tap, it does not crash.

## Default-off

Without the Gradle property nothing here is compiled. At runtime the factory
echo-canceller name is only changed while the tap is enabled; disabling
restores the previous name (never null; the SDK default is `MSWebRTCAEC`).
