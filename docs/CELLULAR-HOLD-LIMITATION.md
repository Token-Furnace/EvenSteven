# Cellular hold music — why native SIM hold music isn't possible

Issue #350 (owner request, Steve, 2026-12-18; rescoped after a feasibility
check). This page records acceptance step 2 of that issue: document the
cellular limitation in `docs/`.

## SIP calls: nothing to build

When EvenSteven puts a SIP call to voip.ms on hold, voip.ms plays Steve's
own pre-recorded hold recording. No in-app hold-music setting is needed
for SIP calls (see also #57, SIP hold confirmation).

## SIM (cellular) calls: an in-app hold-music picker is not possible

Even as the default dialer, EvenSteven is only the UI (`InCallService`).
Cellular voice audio runs from the modem to the microphone/earpiece and
never passes through an app. Hold on a cellular call is an IMS/network
function (3GPP TS 24.610 HOLD; the network plays a tone or silence).

Injecting uplink audio into a cellular call needs privileged
system permissions (`MODIFY_PHONE_STATE` / call-audio-interception),
which are system-app only — the BCP project, for example, needs a
system-app install. Playing music into the microphone from the speaker
is rejected as a design: noise suppression and acoustic echo
cancellation mangle music.

Sources: 3GPP TS 24.610 (HOLD),
https://www.rfc-editor.org/rfc/rfc7088 (IMS hold),
https://developer.android.com/media/platform/sharing-audio-input

## The way to get hold music on SIM calls (issue #350, not yet built)

Route the SIM number's calls through voip.ms so they become SIP calls
handled by EvenSteven, which then gets voip.ms hold recording (and every
other SIP feature):

1. Incoming: carrier call forwarding (unconditional, or no-answer/busy/
   unreachable) from the SIM number to an owned voip.ms DID that rings
   EvenSteven's SIP account (or a ring group). Carrier MMI codes
   (`**21*`, `**61*`, `**62*`, `**67*`), cost and behaviour on Steve's
   carrier are still to be tested on the S25 (acceptance step 1, the
   feasibility spike; only Steve-owned DIDs and allowlisted numbers).
2. Outgoing: place calls via voip.ms with the SIM number as caller ID
   (CallerID override needs the number verified on the account), or keep
   outgoing on cellular.
3. Product step (only if the spike passes): an optional
   "Handle my mobile number through VoIP" setting showing status and how
   to undo forwarding (`##002#`).

Until step 1 passes with proof (caller ID preserved inbound; the far end
hears the voip.ms hold recording on hold, checked via the two-way audio
rig), there is deliberately no in-app setting.
