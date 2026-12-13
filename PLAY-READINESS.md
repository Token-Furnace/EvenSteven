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
