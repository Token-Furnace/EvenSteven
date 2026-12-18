# EvenSteven privacy policy

Updated December 14, 2026 · WikiSteve · Android package `org.evensteven.phone`

EvenSteven is a dialer for mobile and internet calls. You can open it without a WikiSteve account. You choose which mobile line or internet calling service to use. Those services process your communications under their own policies.

## What the dialer uses

- **Contacts and call history.** With permission, EvenSteven uses contact names, photos and numbers on your device for search, caller identification and recent calls. As the default phone app with call log access, it can read Android call records and delete entries you select. Deleting a system record also affects other dialers that read that history.
- **Phone and SIM information.** Android supplies details about available lines, accounts and call state so the app can display the right line and handle calls. Android and your carrier handle cellular calls. They receive dialing information and carry your call.
- **Voice, video and Bluetooth.** The microphone supplies call audio. The camera supplies video when you send video. Bluetooth access lets you use connected audio devices. The people you call and the services carrying the call receive the media you transmit.
- **Internet calls and messages.** You choose the compatible SIP provider or private phone server (PBX). WikiSteve does not provide a SIP account or operate the server for you. The server operator can see the network address used to connect and may infer a general location from it. Logging, retention and location practices vary by operator. When you configure a SIP account, the app registers with that service and may reconnect in the background, including after a restart. Your provider processes authentication data, network addresses, caller and destination identifiers, call timing and routing information. SIP messages travel to the recipient through the configured service. Other participants may see your identity or network address. Your provider may also handle media.
- **Network connections.** The app checks network availability. For non-local SIP accounts outside Tailscale, the Linphone engine can contact Zadarma's STUN service to discover your public network address. That service can see your IP address and port.
- **Optional connections.** Push wake-ups are off by default. If you enable them, the selected UnifiedPush distributor or ntfy server handles subscription identifiers, endpoints or topics and wake-up messages. The default address for direct ntfy connections is ntfy.sh. Your SIP service may receive push registration details. Treat endpoints and topics as sensitive.
- **Optional private networking.** If you enable built-in Tailscale, your chosen network and its coordination service process device identity, authentication and network information to connect your device. When you use Tailscale’s hosted service, its [coordination system](https://tailscale.com/docs/concepts/control-data-planes) handles device metadata, which can include your IP address and approximate geographic location. Your network administrator may be able to see connected devices. Using a paired Bluetooth headset does not require this service.
- **Notifications and diagnostics.** Caller details or messages may appear on the lock screen, depending on your settings. Diagnostic logs may contain addresses, account labels, numbers and network details. Copying a log or push endpoint places it on the device clipboard. Check and redact sensitive details before you share anything.
- **Call recording (optional, off by default).** Recording is off unless you enable it in Settings and confirm with an explicit dialog during an eligible SIP call, with microphone permission granted. Recordings are captured locally on this device only, in private app storage, and are never uploaded or included in backups. Both sides of the conversation are audible in a recording. Recording stops automatically on hold, call end, permission loss, or when you tap Stop. You can delete recordings from private storage, and clearing app storage or uninstalling removes them.

## Protection and retention

EvenSteven protects stored SIP account settings and saved authentication secrets such as ntfy tokens and Tailscale auth keys using Android Keystore-backed encryption. The app stores SIP history, messages and favorites in local databases. Preferences include push endpoints, topics and routing choices. These databases and preferences do not have the same separate encryption as saved SIP credentials. Android app backup is disabled in the manifest.

Internet calling security depends on the provider, account settings and negotiated connection. SIP signaling and call media have separate encryption settings. Some configurations allow unencrypted traffic. A secure signaling connection alone does not guarantee private audio, video or messages.

You can remove SIP accounts from the app, delete messages or conversations, and delete call records. Removing a SIP account leaves messages, favorites and call history in place. The recent calls list shows a limited number of entries. Older records can remain in the database even when you no longer see them. Use **Clear SIP** in Recents to delete all local SIP call entries. Local records have no automatic expiry. You can clear app storage in Android settings or uninstall EvenSteven to remove app-local data. Clearing storage removes local configuration, so keep any information you need to set up the app again.

Android contacts, system call history, clipboard copies and records held by recipients or providers may remain after uninstalling. Manage Android permissions and the default phone role in system settings. Contact the relevant service to revoke access, close an external account or ask about its retention and deletion practices.

## Contact

For privacy or deletion questions, use the [Contact Us form](https://www.aitokenfurnace.com/contact/). Include the app version and a brief description. Do not send passwords, authentication keys, private messages or call records.
