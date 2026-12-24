# linphone-patch: #831 call-volume step on audio route switches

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
against its `classes.jar` + the compile SDK's `android.jar`, replaces exactly
that one class in `classes.jar` (nested classes stay upstream), and repacks the AAR with fixed entry order and
timestamps (same inputs, same bytes). It refuses to write an AAR whose patched
class still references `adjustStreamVolume` or `adjustSuggestedStreamVolume`.

`app/build.gradle.kts` (`patchLinphoneAar`) resolves the upstream AAR in the
`linphoneUpstream` configuration, runs this script, and puts the repackaged AAR
on the app classpath while excluding the unpatched artifact from the
`:engine-linphone` project dependency.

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
dependencies). The script prints the upstream sha256, an inputs fingerprint and
the patched AAR sha256.
