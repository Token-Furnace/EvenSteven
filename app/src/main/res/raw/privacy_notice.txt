# EvenSteven privacy notice — draft for in-app use

> Draft only — maintainer review needed before use.

## What's collected

EvenSteven is a phone dialer with no account of its own. With permission, it uses contacts (names, numbers, photos on this device) for search and caller ID, call history for recents, and phone/SIM labels so you can choose the right line. It uses the microphone for call audio, the camera only when you send or accept video, and Bluetooth only for a headset you choose. Notifications may show caller or message details on the lock screen.

## What's sent where

Cellular calls send the dialled number through Android and your carrier. Internet (SIP) calls send your sign-in details, the address you call, messages, and voice or video to the SIP server and person you chose; that server can see your network address. For most non-local SIP accounts, the app may contact `stun.zadarma.com` to find your public network address. Optional push wake-ups (off by default) send subscription details to the distributor or ntfy server you pick. Optional embedded Tailscale (off by default) sends device identity and sign-in details to the control service you pick.

## What's stored locally

Settings, selected line, SIM nicknames, SIP history, favourites and SIP messages stay on this device. Saved SIP passwords, the Tailscale auth key, the ntfy token and push keys are encrypted with Android Keystore; other local settings and databases are not separately encrypted. App backup is off.

## Permissions rationale

Network permissions support internet calls, push and Tailscale. Microphone, audio and Bluetooth support call sound. Camera supports video. Phone/SIM permissions support cellular calls. Contacts and call-log permissions support names and history; call history is used only as the default phone app. Notifications, full-screen and vibration support incoming alerts. Foreground services keep calls working in the background, and boot permission can restart background SIP if you enable it.

## Your controls and deletion

You can remove a SIP account, delete messages or selected call entries, and use Clear SIP to delete local SIP history. Removing an account does not delete messages or history, and older records may remain even when not shown. Clearing app storage or uninstalling removes app-local data, but copies held by Android, carriers, providers or the other person may remain.

## Contact

Privacy questions: [MAINTAINER TO INSERT checked contact route — do not publish this placeholder]. Never send passwords, keys, messages or call records.
