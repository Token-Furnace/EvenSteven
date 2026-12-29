# Google Play release review

**Development only. Production submission is on hold.** Each release owner must
record the exact source revision, bundle SHA-256, signing identity, review date,
policy links, test receipts and reviewer. Recheck requirements before submission.
A passing CI run alone cannot authorize publication.

- [ ] Compare the merged release manifest and SDK inventory to the reviewed
  permission list. Verify the current [target API](https://support.google.com/googleplay/android-developer/answer/11926878),
  release lint, minification, upload signing, Play App Signing and 16 KB alignment
  of every shipped 64-bit library in the delivered APKs.
- [ ] Test first launch, denied and revoked permissions, role loss during reads,
  restricted profiles and reinstatement. Only request or use call-log access as
  the current default phone app. Carrier SIM texting ships in the normal build
  (#1299): keep the SMS permission declarations reviewed (Play Console
  declaration for SMS permissions, [permission declarations](https://support.google.com/googleplay/android-developer/answer/10208820))
  before submission; SIP messages are distinct from carrier SMS.
- [ ] Before any carrier SMS enablement, verify the persisted inbound-alert preference (`sms_saved_senders_only`, default off = alert all) against the `decideInboundAlert` semantics in `docs/SMS-ROLE-DUTIES.md` §5.
- [ ] Check each [foreground service and full-screen intent](https://support.google.com/googleplay/android-developer/answer/16558241)
  against actual use. Review the specialUse declaration and background
  startup, incoming call UI, microphone, camera and notifications. Supply Play
  Console declarations, instructions and demonstrations where required.
- [ ] Review contacts, logs, recordings, SIP, push, mesh and relay endpoints,
  backups and third-party SDK data flows. Publish an accurate, accessible
  [privacy policy](https://support.google.com/googleplay/android-developer/answer/10144311)
  in-app and in the listing, complete Data safety, and verify any required
  disclosures and consent before collection.
- [ ] Recording-specific (issue #60): confirm the Play Console Data safety
  section declares audio recording as user-initiated, on-device only, never
  collected/transmitted/shared; verify the in-app consent dialog and the
  `RECORDING` disclosure text match shipped behavior; confirm the FGS
  `microphone` type question on Android 14+ with a device build. Do not ship
  recording enabled-by-default in any variant.
- [ ] Live-caption-specific (issue #834), for every build but the engine-free
  and F-Droid ones: confirm the Data
  safety answers for on-device speech recognition, stored call text, the
  one-time model download from the pinned model archive hosts (`github.com`,
  redirected to `release-assets.githubusercontent.com`; IP address and Android
  User-Agent reach that host) and reading captions over remote control
  (switch-on lab builds only — default builds ship no remote control, see
  docs/REMOTE-CONTROL.md); verify the in-app consent dialog.
  EvenSteven does not save call audio for a later write-up; audio saved by an
  older version is deleted when the new version first starts.
  Do not ship captions enabled by default in a release build.
- [ ] Problem-report-specific (issue #828), Data safety answers before release.
  All are optional and user-initiated (nothing leaves the phone without a tap):
  - Personal info, email address: collected, optional, for developer
    communications (answering the report).
  - App info and performance, crash logs and diagnostics: collected, optional,
    for app functionality.
  - App activity, other user-generated content (what the person typed):
    collected, optional, for app functionality.
  - Encrypted in transit: yes. Deletion: automatic after 30 days, earlier on
    request with the receipt number. Not sold, not used for advertising.
  - Cloudflare processes it for us as a service provider (not "shared").
  - The GitHub path hands the text to the user's browser; what they submit
    there is public under their own account.
- [ ] Verify distinctive user value, independent branding and icon, screenshots,
  locale text, licensing, source availability and accurate store claims. Keep
  upstream credits. Remove unproven claims before listing.
- [ ] Complete account verification, content rating, audience, reviewer access
  and applicable [closed testing](https://support.google.com/googleplay/android-developer/answer/14151465).
  Verify real incoming and outgoing calls on supported devices before promotion.

## Reviewer access for the combined dialer

Recheck these paths against the exact Play-delivered version, including optional
modules. Do not use a production subscriber account or grant access to a private
network. Keep passwords and keys out of the repository, images and logs.

| Path | What the reviewer needs | Acceptance check |
| --- | --- | --- |
| Launch, settings and dial pad | No EvenSteven account | Start with clean app data and open Lines & Settings using the gear at the top of the dialer. |
| Cellular call controls and history | Android default phone role and relevant permissions, mobile service for a real mobile call | Check the role prompt, refusal path, and behavior with a test SIM. No paid or emergency test calls. |
| Lines & Settings → SIP Accounts → Add | Dedicated working SIP test identity, server, transport and test destination | Prove registration and a two-way call from a clean install. Limit the test service to test extensions without external dialing. Verify incoming calls and messaging where offered. |
| Built-in Tailscale (no VPN slot) | Isolated test network and reusable reviewer access | Confirm that a second clean installation can join independently and reach only test resources. |

Suggested opening for the combined build’s reviewer instructions

> EvenSteven requires no app account or subscription. To make and receive
> mobile calls, use a device with active mobile service, select EvenSteven
> as the default phone app and grant the requested phone permissions.
> No SIP or Tailscale sign-in is needed for mobile calls. Optional internet
> calls and private networking use services chosen by the user.

Provide the verified service-specific steps separately. Only describe call
screening if the delivered build includes it and its role flow has been tested.

Follow [Google's sign-in instructions](https://support.google.com/googleplay/android-developer/answer/15748846).
An accessible configuration form alone does not demonstrate working service
access. Supply English directions and verified, reusable credentials for each
restricted path in Play Console. Check that no sign-up, purchase, one-time
code, reviewer-owned account or developer intervention is needed. Rehearse
from outside the development network. Keep the test service available for
subsequent reviews, and update Console details when access changes.

Before submitting, compare [the privacy policy](PRIVACY.md) with the delivered
manifest, native SDK behavior, reachable network services and Data safety form.
Check the public policy URL signed out and open it from the installed app.
## Before any Play upload

Keep a dated release record outside the source tree. Record package, version
code, track, revision, artifact digests, public certificate fingerprints,
reviewer, decision and supporting evidence for each gate. Leave missing evidence
open. Revisit affected decisions whenever code, dependencies, signing, policy or
listing changes. Keep private data, test accounts and signing material out of
issues, CI, prompts and release records.

1. Review the current [Developer Program Policies](https://play.google/developer-content-policy/)
   against the actual build and every enabled module. Compare the listing and
   declarations to the checklist above. Document any policy changes, exceptions
   and applicable export requirements. Verify the account owner's
   [Play declarations](https://support.google.com/googleplay/android-developer/answer/9859152?hl=en)
   and [Play App Signing terms](https://play.google/play-app-signing-terms/)
   acceptance in Console. Record who accepted and when. An existing dashboard
   alone does not establish compliance.
2. Build the release and run the same merged manifest check as CI.

   ```sh
   python3 scripts/check_play_manifest.py app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml
   ```

   The 35 permissions in `scripts/play-permissions.txt` describe the
   existing build. They do not establish Play approval. Review each change
   against current policy, purpose, role, runtime tests and disclosures before
   editing that list. Review scoped permissions explicitly in the checker.
   `CHANGE_NETWORK_STATE` lets the optional carrier voicemail client request the
   selected SIM’s mobile network when “Use mobile data only” is on. This adds
   no runtime permission dialog. Verify that failed requests never send mailbox
   traffic over Wi-Fi. Review the carrier login, message downloads and local
   storage in the privacy notice and Data safety answers before Play submission.
   `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`: declare in Play Console under the
   calling/UVoIP category for apps that cannot use FCM (third-party SIP
   registration); it is used only for the user-confirmed battery-exemption
   dialog so incoming SIP calls can ring while the phone sleeps.
   Use bundletool to validate the actual AAB and dump each module manifest.
   Compare package, version, permissions and delivery conditions to the review.
3. Before first enrollment, confirm the developer's permanent app signing
   certificate and a restore-tested private backup. For
   [cross-store updates](https://developer.android.com/studio/publish/app-signing),
   supply that existing key through Google's official secure import process.
   Stop if Console proposes a different signing identity or enrollment is unclear.
   Google cannot return the app signing key. Review its authority to generate
   and optimize APKs and retain backups under the terms. Register a
   [separate upload certificate](https://support.google.com/googleplay/android-developer/answer/9842756?hl=en).
4. Sign the AAB with the upload key in the private release environment. Use
   independently recorded public SHA-256 certificate fingerprints, never values
   inferred from the candidate. Run with JDK 17 or later.

   ```sh
   java scripts/VerifyPlayUpload.java "$AAB" "$UPLOAD_CERT_SHA256" "$APP_CERT_SHA256"
   sha256sum "$AAB"
   ```

   Stop on any failure. Match the exact upload digest to the release record.
   This verifies the bundle's upload signature and distinct certificate pins.
   It cannot establish which key Google will use or validate app behavior.

## Before promotion

- [ ] For the tested version, verify every Play-delivered base and split APK
  with `apksigner verify --print-certs`. Match the app signing SHA-256 against
  the trusted release record and Console. Check the GitHub and reproducible
  F-Droid APKs against that same identity before claiming compatibility.
  Test sequential upgrades with increasing version codes and retained data.
  Investigate any mismatch before promotion.
- [ ] For this personal account, finish app setup and run the
  [closed test](https://support.google.com/googleplay/android-developer/answer/14151465?hl=en).
  At application time verify at least 12 testers are still opted in and each
  has been continuously opted in for the preceding 14 days. Internal testing
  does not count. Record engagement, feedback, changes and readiness evidence
  without tester identities. Recheck current Console requirements.
- [ ] Apply for production access and record Google's decision. Eligibility
  to apply, production access, release review and public availability are
  separate milestones. Verify the delivered version on the intended track.
