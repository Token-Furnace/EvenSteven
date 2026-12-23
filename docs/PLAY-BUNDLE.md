# Google Play bundle

Owner decision, 2026-12-23: the Play build has SIM calling and texting, call
screening, SIP calling and texting, and live captions, starting with the first
closed test. This replaces the earlier decision to keep SMS out of the Play
build. All other builds keep their old contents.

## Build

```sh
gradle :app:bundleSmsRoleProofRelease -PplayShip=true -PsmsRoleProof=true -PsmsProofShip=true \
  -PabiSplits=true -PmoonshineEngine -PlinphoneTapNative
```

A missing flag stops the build. The version code is `B*10`
([RELEASING.md](RELEASING.md) section 1), with `B` at least 15: the first
bundle is 150, above every lab build on the test phones. Play never accepts a code twice, so
raise `B` between uploads.

## Checks

`scripts/check_play_manifest.py --mode sms` compares the merged manifest with
the exact permission list and the exact SMS entry points.
Without `--mode` it still refuses every SMS permission and entry point.

## Before uploading

- The default-SMS duties are proven on an emulator, and real SIM sending and
  receiving on a phone ([SMS-NONPLAY-RELEASE.md](SMS-NONPLAY-RELEASE.md), ship gates).
- The app asks for the default SMS role first. Android grants the SMS
  permissions with the role; the app never asks for them separately.
- SMS access stops when the role is lost.
- The declaration, demo video, Data safety answers and privacy page match the build.
