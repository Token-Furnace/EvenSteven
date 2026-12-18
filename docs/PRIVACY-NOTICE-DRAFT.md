# EvenSteven privacy notice — draft for in-app use

> Draft only — maintainer review needed before use.

## What's collected

EvenSteven is a phone dialer with no account of its own. With permission, it uses contacts (names, numbers, photos on this device) for search and caller ID, call history for recents, and phone/SIM labels so you can choose the right line. It uses the microphone for call audio, the camera only when you send or accept video, and Bluetooth only for a headset you choose. Notifications may show caller or message details on the lock screen, depending on your notification settings. Diagnostic logs may contain network addresses, account labels, numbers and other details; copying a log or a push endpoint puts it on the clipboard for other apps to read, so check and redact sensitive details before sharing anything.

## What's sent where

Cellular calls send the dialled number through Android and your carrier. Internet (SIP) calls send your sign-in details, the address you call, messages, and voice or video to the SIP server and person you chose; WikiSteve does not provide a SIP account or operate that server for you; that server can see your network address and may be able to infer a general location from it; logging and retention practices vary by operator, and the app may reconnect in the background, including after a restart. Signaling and media encryption have separate settings here and at your provider, and some configurations allow unencrypted traffic, so a secure signaling connection alone does not guarantee private audio, video or messages. For most non-local SIP accounts, the app may contact `stun.zadarma.com` to find your public network address; that service can see your IP address and port. Optional push wake-ups (off by default) send subscription details to the distributor or ntfy server you pick (ntfy.sh is the default for direct ntfy connections); your SIP service may also receive push registration details. Treat push endpoints and topics as sensitive. Optional embedded Tailscale (off by default) sends device identity and sign-in details to the control service you pick; with Tailscale's hosted service, its coordination system can handle metadata that includes your IP address and approximate geographic location, and your network administrator may be able to see connected devices.

## What's stored locally

Settings, selected line, SIM nicknames, SIP history, favourites and SIP messages stay on this device. Saved SIP passwords, the Tailscale auth key, the ntfy token and push keys are encrypted with Android Keystore; other local settings and databases are not separately encrypted. App backup is off.

## Optional features

Local call-screening rules, when the screening role is granted, are evaluated on this device from caller presentation details; the rules you set are stored in the app's local settings. If you configure a SOCKS5 signaling proxy or a media-relay policy on a SIP account, those settings are saved with the account (proxy credentials encrypted like the SIP password). Call recording is off unless you turn on recording consent and start it during a call; recordings are written to the app's private storage on this device.

## Permissions rationale

Network permissions support internet calls, push and Tailscale. Microphone, audio and Bluetooth support call sound. Camera supports video. Phone/SIM permissions support cellular calls. Contacts and call-log permissions support names and history; call history is used only as the default phone app. Notifications, full-screen and vibration support incoming alerts. Foreground services keep calls working in the background, and boot permission can restart background SIP if you enable it.

## Your controls and deletion

You can remove a SIP account, delete messages or conversations or selected call entries, and use Clear SIP to delete local SIP history. Removing an account does not delete messages, favourites or history, records have no automatic expiry (older records may remain even when they drop off the recents list), and deleting a system call-log entry also affects other dialers that read that history. Clearing app storage or uninstalling removes app-local data (including your setup, so keep any information you need to set up the app again), but copies held by Android contacts and call history, the clipboard, carriers, providers or the other person may remain.

## Contact

Privacy questions: [MAINTAINER TO INSERT checked contact route — do not publish this placeholder]. Never send passwords, keys, messages or call records.
