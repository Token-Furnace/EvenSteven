# linphone-patch: changes to the prebuilt Linphone SDK

1. #831: no call-volume step on audio route switches (below).
2. G.729: the SDK opens our codec plugin ([G.729](#g729)).


The pinned prebuilt Linphone SDK (`org.linphone:linphone-sdk-android:5.5.52`,
declared by `:engine-linphone`) runs an
`adjustSuggestedStreamVolume` + `adjustStreamVolume` pair from native
soundcard open: `msaaudio_player.cpp` schedules
`anroid_snd_write_require_volume_hack_depending_on_stream` once the AAudio
stream reaches `STARTED` (`volumeHackRequired`), which calls
`ms_android_sound_utils_hack_volume` (`androidsound_utils.cpp`) and from there
`MediastreamerAndroidContext.hackVolumeOnStream(int)` over JNI.

The pair is meant to raise and lower the volume so it nets to zero ("no sound
until the volume changed" workaround), but on a route switch the two adjusts can
land on different devices, so the call volume steps instead:

- measured on device: `RAISE` hit the earpiece (1 -> 3) and `LOWER` hit
  Bluetooth (15 -> 14), 0.4 s apart;
- Bluetooth -> speaker was measured 2 of 2 lowering the speaker level 5 -> 4;
- one return to Bluetooth left the earpiece at 3 instead of 1.

No SDK switch disabled it in the 5.4 line this patch was first written for.
5.5 has `sound/android_disable_volume_workaround`; the patch is kept so the
behaviour does not depend on a setting. An an app-side snapshot/restore repair was
device-proven worse (the snapshot is taken mid-pair, so it restores the wrong
device's volume) and was removed.

## The patch

`MediastreamerAndroidContext.java` is the 5.5.52 source with only the body of
`hackVolumeOnStream(int)` replaced by a no-op. The signature stays, because the
native `GetStaticMethodID("hackVolumeOnStream", "(I)V")` must keep resolving;
the native libraries are not rebuilt and stay byte-identical.

`build-linphone-aar.py` takes the upstream AAR, compiles the patched source
against its `classes.jar` + the compile SDK's `android.jar`, and repacks the AAR
with fixed entry order and timestamps (same inputs, same bytes). Normal builds
require one of the exact prebuilt AAR hashes in the script and add G.729 to
`BuildConfig`. The F-Droid recipe opts into source-built mode and passes the
SHA-256 of the one source-built AAR at the resolved Maven coordinate. That mode
checks both recipe ABIs for ELF libraries and the G.729 encoder and decoder
linked into `libmediastreamer2.so`. The source build has no separate G.729
plugin; its `BuildConfig` must not try to load one and is preserved byte-for-byte.
The patch still checks class/JNI members and rejects references to
`adjustStreamVolume` or `adjustSuggestedStreamVolume`.

`app/build.gradle.kts` (`patchLinphoneAar`) resolves the upstream AAR in the
`linphoneUpstream` configuration, runs this script, and puts the repackaged AAR
on the app classpath while excluding the unpatched artifact from the
`:engine-linphone` project dependency.

## G.729

Belledonne Communications publishes no SDK binary with G.729, so that nobody
bundles the GPL codec in a closed app by accident
([linphone-developers, 2022-11-29](https://lists.nongnu.org/archive/html/linphone-developers/2022-11/msg00024.html);
`ENABLE_G729` is `OFF` in the SDK's `cmake/Options.cmake`). The published SDK
does contain the payload type and the offer/answer rules. Two pieces are added:

- `app/src/main/jniLibs/*/libmsbcg729.so`: Belledonne's codec
  [bcg729](https://github.com/BelledonneCommunications/bcg729) 1.1.2 and
  mediastreamer2's own filter `g729.c`, both unmodified, plus `msbcg729/plugin.c`,
  which registers them. Built by `scripts/build-libmsbcg729.sh` against the
  libraries of the published AAR. The file is the same for SDK 5.4.129 and 5.5.52
  except for the linker's build ID.
- `BuildConfig.java`: adds `libmsbcg729.so` to the list of plugins the SDK opens.
  The script fails if the SDK's own list changes.

Licence: bcg729 GPL-3.0-or-later, `g729.c` AGPL-3.0-or-later like the rest of
mediastreamer2; both fit EvenSteven's GPL-3.0. Patents: the bcg729 README states
that those covering the 1996 specification have expired.

The F-Droid recipe deletes the prebuilt plugin and builds the SDK with
`-DENABLE_G729=ON` instead. It applies the same malformed-payload guard to
the pinned SDK decoder source before compiling. The x86_64 file is for
emulators; packaging excludes that ABI from releases.

To update: change the bcg729 commit in the script, create the new manifest in
`scripts/pins/`, run the script with `--install`.

## Guard

`app/src/test/java/org/evensteven/phone/linphone/LinphoneVolumeHackGuardTest.kt`
parses the constant pool of the `MediastreamerAndroidContext` class that is
actually on the test classpath and fails if it references either adjust method;
a second test pins this wiring, so a revert to the upstream artifact fails even
in an engine-free build where the SDK is absent.

## Rebuilding by hand

```
python3 linphone-patch/build-linphone-aar.py \
    --upstream /path/to/linphone-sdk-android-5.5.52.aar \
    --android-jar "$ANDROID_HOME/platforms/android-36/android.jar" \
    --output /tmp/linphone-sdk-android-5.5.52-volume-hack.aar
```

The upstream AAR is the pinned Maven artifact (its POM declares no
dependencies). For an F-Droid source-built AAR, add `--source-built
--expected-sha256 SHA256`, using the digest of the exact 5.5.52 Maven-local AAR
copied by the recipe. The script prints the upstream sha256, an inputs
fingerprint and the patched AAR sha256.
