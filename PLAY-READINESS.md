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
