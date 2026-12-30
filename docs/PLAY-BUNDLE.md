# Google Play bundle

Owner decision, 2026-12-23: the Play build has SIM calling and texting, call
screening, SIP calling and texting, and live captions, starting with the first
closed test. This replaces the earlier decision to keep SMS out of the Play
build.

The Play bundle is the normal release build from main, bundled: no special
flavor, no Play-only switches. Every capability the release build carries
(SIM texting since #1299, captions) is in the bundle by being in the
release build.

## Build

```sh
bash scripts/gradle-release.sh :app:bundleRelease :app:testReleaseUnitTest
```

Use the script, not `gradle` itself: R8 can damage the Kotlin metadata and
still report success (#1606). The script turns that into a failed build.

CI runs the release unit tests in the same gradle call as the bundle build.

`-PabiSplits` must not be combined with the bundle: Gradle refuses a bundle
with APK splits, and Play splits the bundle by ABI itself. The version code is
`B*10+2` (docs/RELEASING.md section 1), the same as the arm64-v8a APK, with
`B` at least 15: the first v1.2.0 bundle is 162. Play never accepts a code twice, so raise
`B` between uploads: `B = 16` gives 162, `B = 17` gives 172, and so on.

## Checks

`scripts/check_play_manifest.py --mode sms` compares the merged manifest with
the exact permission list and the exact SMS entry points.
Always pass `--mode sms`: every build now has the SMS entry points, and
without it the check refuses them.

CI builds the bundle, runs the release unit tests on that same build, checks
the merged manifest, dumps the version code, rebuilds arm64 splits from the
bundle with a throwaway keystore and verifies their 16 KB alignment and the
required libraries (job "Build and verify the Google Play bundle" in
.github/workflows/android-ci.yml).

## Before uploading

- The default-SMS duties are proven on an emulator, and real SIM sending and
  receiving on a phone ([SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md), ship gates).
- The app asks for the default SMS role first. Android grants the SMS
  permissions with the role; the app never asks for them separately.
- SMS access stops when the role is lost.
- The declaration, demo video, Data safety answers and privacy page match the build.

## Store listing (Play only)

Short description:

> Calls and texts for your SIM and internet lines in one app

Add to the full description:

> Use EvenSteven as your default phone and SMS app. Send and receive texts and
> picture messages on your SIM, and texts on your SIP and voip.ms lines. SIM
> texting works only while EvenSteven is your default SMS app.

## Data safety: messages

| Play data type | Answer |
|---|---|
| SMS or MMS | Collected, optional, app functionality |
| Other in-app messages | Collected, optional, app functionality |
| Photos | Collected, optional, app functionality |

Text for the privacy page and the reviewer notes:

> Texts on a SIM line go only through your mobile carrier. Texts on a SIP or
> voip.ms line go over the internet to that provider. If you set up a message
> relay or an ntfy mailbox for a voip.ms line, long texts and pictures on that
> line also pass through that server.

Never state that messages do not leave the phone.
