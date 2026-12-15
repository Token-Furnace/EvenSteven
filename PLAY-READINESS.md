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
  the current default phone app. Keep SIM SMS out until default SMS duties,
  role checks, and [permission declarations](https://support.google.com/googleplay/android-developer/answer/10208820)
  are verified. SIP messages are distinct from carrier SMS.
- [ ] Check each [foreground service and full-screen intent](https://support.google.com/googleplay/android-developer/answer/16558241)
  against actual use. Review the inherited dataSync fallback and background
  startup, incoming call UI, microphone, camera and notifications. Supply Play
  Console declarations, instructions and demonstrations where required.
- [ ] Review contacts, logs, recordings, SIP, push, mesh and relay endpoints,
  backups and third-party SDK data flows. Publish an accurate, accessible
  [privacy policy](https://support.google.com/googleplay/android-developer/answer/10144311)
  in-app and in the listing, complete Data safety, and verify any required
  disclosures and consent before collection.
- [ ] Verify distinctive user value, independent branding and icon, screenshots,
  locale text, licensing, source availability and accurate store claims. Keep
  upstream credits. Remove unproven claims before listing.
- [ ] Complete account verification, content rating, audience, reviewer access
  and applicable [closed testing](https://support.google.com/googleplay/android-developer/answer/14151465).
  Verify real incoming and outgoing calls on supported devices before promotion.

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

   The 28 initial permissions in `scripts/play-permissions.txt` describe the
   existing build. They do not establish Play approval. Review each change
   against current policy, purpose, role, runtime tests and disclosures before
   editing that list. Review scoped permissions explicitly in the checker.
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
