# EvenSteven privacy notice

> The full policy is published at https://www.aitokenfurnace.com/projects/evensteven/privacy/. This in-app text mirrors it.

## What's collected

EvenSteven is a phone dialer with no account of its own. With permission, it uses contacts (names, numbers, photos on this device) for search and caller ID, call history for recents, and phone/SIM labels so you can choose the right line. It uses the microphone for call audio, the camera only when you send or accept video, and Bluetooth only for a headset you choose. Notifications may show caller or message details on the lock screen, depending on your notification settings. Diagnostic logs may contain network addresses, account labels, numbers and other details; copying a log or a push endpoint puts it on the clipboard for other apps to read, so check and redact sensitive details before sharing anything.

## What's sent where

Cellular calls send the dialled number through Android and your carrier. Internet (SIP) calls send your sign-in details, the address you call, messages, and voice or video to the SIP server and person you chose; WikiSteve does not provide a SIP account or operate that server for you; that server can see your network address and may be able to infer a general location from it; logging and retention practices vary by operator, and the app may reconnect in the background, including after a restart. Signaling and media encryption have separate settings here and at your provider, and some configurations allow unencrypted traffic, so a secure signaling connection alone does not guarantee private audio, video or messages. For most non-local SIP accounts, the app may contact `stun.zadarma.com` to find your public network address; that service can see your IP address and port. Optional push wake-ups (off by default) send subscription details to the distributor or ntfy server you pick (ntfy.sh is the default for direct ntfy connections); your SIP service may also receive push registration details. Treat push endpoints and topics as sensitive. Optional embedded Tailscale (off by default) sends device identity and sign-in details to the control service you pick; with Tailscale's hosted service, its coordination system can handle metadata that includes your IP address and approximate geographic location, and your network administrator may be able to see connected devices.

## What's stored locally

Settings, selected line, SIM nicknames, SIP history, favourites and SIP messages stay on this device. Saved SIP passwords, the Tailscale auth key, the ntfy token and push keys are encrypted with Android Keystore; other local settings and databases are not separately encrypted. App backup is off.

## Optional features

If you give EvenSteven the call-screening role, which is separate from your phone and SMS apps, it looks at each incoming cellular call: the number, whether caller ID is shown or withheld, and the contact name Android has already looked up. It applies your on-device rules, such as contacts-only, rejecting withheld numbers, or your own blocked and allowed numbers, and can silently reject a call. Decisions happen on your phone; the app sends no call details anywhere and keeps no screening history. A rejected call is silenced and gets no notification, but still appears in your call log. If you remove the role or access, calls simply ring.

If you choose EvenSteven as your default SMS app (in builds that offer that role), EvenSteven receives your text messages from Android, reassembles messages that arrive in several parts, and saves each complete message in its own private database. It also writes the message into your phone's standard SMS inbox so it appears in your messages, and it may show a notification. To decide whether to notify you, it checks your contacts, only if you have given contacts access. Messages you send go from the SIM you chose to your mobile carrier. The SMS feature sends them nowhere else, and app backup is off. The private copy stays until you clear the app's data; the inbox copy stays until you delete it. In this proof, MMS is only checked, not saved or shown. If you configure a SOCKS5 signaling proxy or a media-relay policy on a SIP account, those settings are saved with the account (proxy credentials encrypted like the SIP password). Call recording is off unless you turn on recording consent and start it during a call; recordings are written to the app's private storage on this device.

Live captions are optional and off by default. In builds that include them, captions turn what you and the other person say on internet (SIP) calls into text using speech recognition that runs on your phone. They do not work on mobile (SIM) calls. The other person is not told by the app; tell them, and ask first where the law requires it. The model is downloaded over HTTPS from download.moonshine.ai, only after you turn captions on and agree. The app only requests the model files: that server sees your IP address, which files you ask for, and Android's standard request header, which names your Android version and phone model. No audio, text, phone numbers or identifiers from EvenSteven are sent. The text of both sides is kept with the call in the app's private database until you delete that call (or use Clear SIP, clear app storage or uninstall). If you turn on remote control, a device you paired can, during its session, receive captions as they are written and recent ones still held in memory, and can view and operate the app's screens, including saved transcripts.

## Permissions rationale

Network permissions support internet calls, push and Tailscale. Microphone, audio and Bluetooth support call sound. Camera supports video. Phone/SIM permissions support cellular calls. Contacts and call-log permissions support names and history; call history is used only as the default phone app. Notifications, full-screen and vibration support incoming alerts. Foreground services keep calls working in the background, and boot permission can restart background SIP if you enable it.

## Your controls and deletion

You can remove a SIP account, delete messages or conversations or selected call entries, and use Clear SIP to delete local SIP history. Removing an account does not delete messages, favourites or history, records have no automatic expiry (older records may remain even when they drop off the recents list), and deleting a system call-log entry also affects other dialers that read that history. Clearing app storage or uninstalling removes app-local data (including your setup, so keep any information you need to set up the app again), but copies held by Android contacts and call history, the clipboard, carriers, providers or the other person may remain.

## Contact

Privacy questions: use the Contact Us form at https://www.aitokenfurnace.com/contact/. Include the app version and a brief description. Never send passwords, authentication keys, private messages or call records.
