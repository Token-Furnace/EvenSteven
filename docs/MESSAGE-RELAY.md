# Long texts and pictures on a voip.ms line (issue #42)

voip.ms turns every incoming text over 160 characters, and every picture, into
MMS. It offers MMS by email, phone forward, URL callback, webhook, SMPP, its
portal and its API. It does not offer it over SIP, so a SIP line never sees
these messages. This page says how EvenSteven gets them.

## 1. Where the voip.ms login lives

**Decided by the owner on 2026-12-19: b and c together.** voip.ms alerts a small
server of the owner, and that server also holds the voip.ms login for sending.
The login is never in the app.

The API has one password for the whole account: numbers, routing, balance.
It only answers addresses on an allowlist. We found no documented restricted
password, for example for one number or for messages only.

| Choice | Good | Bad |
|---|---|---|
| a. API login in the app | no server | a lost or hacked phone gives away the whole account; a phone's address changes all the time, so the allowlist would have to be opened to everybody |
| b. Relay at home holds the login | the phone holds a token that only opens messages of one number; the allowlist stays at one address; the token can be replaced without touching voip.ms | a small always-on computer is needed |
| c. Callback into the same relay | new messages are known at once, without asking; receiving alone needs no API login anywhere | the relay must be reachable from the internet; sending still needs the API login on the relay |

In plain words: losing the phone must not mean losing the phone company account.
voip.ms's own phone app has no other way that we could copy: its settings only
contain SIP messages, and its picture upload is switched off.

## 2. Receiving

| Delivery by voip.ms | Verdict |
|---|---|
| Webhook | **the way in**: voip.ms calls the server about 2 seconds after it has the message |
| API list | only to catch up after the server was off, and for handset receipts |
| URL callback | same speed, but it damages quotation marks and has no time zone; not used |
| Email | works today for people and stays as it is; the app would need a mailbox login |
| Phone forward, SMPP | another phone or a business service; not used |

Measured on a test number on 2026-12-19:

- The webhook is a JSON POST with voip.ms's message number (the same as in the
  API list), sender, receiver, exact text with emoji and line breaks, UTC time,
  and a link for each picture. Receiving needs no API login.
- It is not signed. So its address carries a 256-bit secret, and the server
  checks the number, sizes and that pictures come from voip.ms.
- A refused webhook was not repeated within 50 minutes (a URL callback was,
  after 33 to 42 minutes). So the server asks the list when it starts and every
  5 minutes. voip.ms sometimes answers the list with nothing; it asks again.
  This needs the login: a server that only receives misses what voip.ms sends
  while it is off.
- The picture links open without a login, still after 4 hours; how long they
  live is not documented. The server fetches a picture at once,
  keeps it 60 days, and gives it only to the paired phone. Links are never
  logged or passed on.
- Between two voip.ms numbers of the same account about half of the MMS (12 of
  23) never reached the receiving number's own list, also without any webhook.
  All messages from a mobile phone did. Test with a mobile phone.
- voip.ms refuses a second settings change within some seconds
  (`sms_wait_message`). The switch command waits and tries again.

No duplicates: short texts go to SIP, so the server ignores them, unless the
number has no SIP delivery and the server is told to take them too.

### Reaching the server from the internet

| | Tailscale Funnel | Cloudflare Tunnel |
|---|---|---|
| Cost | free | free |
| Needs | a Tailscale account | a Cloudflare account and an own domain; without them only a temporary address that changes |
| Who can read the messages | nobody on the way: encryption ends on the server | Cloudflare, encryption ends there |

Funnel, with one random path. Nothing is opened on the router.

### The phone

- Pairing: the server shows a QR code with its address and a code that works
  once, for ten minutes. The phone gets a token for one number. Pairing again
  replaces it; `unpair` removes it at once.
- Waking: the server calls the phone's UnifiedPush address with one fixed word,
  without number or text. Without push the app looks when it opens, when the
  network returns and each minute while it runs.
- The app knows only a message source, not this server, so another source can
  take its place.

### Running it

In `tools/voipms-mms-relay`, with `config.json` (see the top of `relay.py`) and
the two login files in `/srv/relay`, owned by user 1000. `bind` stays loopback:

```
docker build -t relay . && docker run -d --restart unless-stopped --name relay --network host -v /srv/relay:/data relay
tailscale funnel --bg --set-path=/SOME-RANDOM-PATH http://127.0.0.1:8790
docker exec -it relay python3 /app/manage.py config.json alerts NUMBER on
docker exec -it relay python3 /app/manage.py config.json pair NUMBER
```

The address with that path is `public_url`. Switch off: `alerts NUMBER off`,
then `tailscale funnel reset` (this removes every Funnel path of that computer).

### The number's settings

`manage.py CONFIG alerts NUMBER on` shows what it will change, asks, changes only
the webhook, and compares all other settings afterwards. Email forwarding
stays. `off` puts the old webhook setting back.

## 3. Sending

- Up to 160 characters (70 with letters or emoji outside the basic SMS set):
  SIP MESSAGE, as before. Longer, up to 2048, and pictures: MMS. Without a
  relay a long text goes over SIP, and voip.ms splits it into several texts.
- MMS only goes to North American phone numbers, never to extensions.
- Sending with the line's own 3CX token needs no message server of the
  owner's own: the app posts straight to voip.ms with the token of that one
  line (the number must have the 3CX webhook on in its voip.ms settings).
  The token cannot fetch, so receiving is unchanged: it stays on the number's
  3CX webhook, by mailbox (ntfy — an ntfy server is still needed for
  receiving) or by the relay above. On the token route one request carries
  one recipient (a list is not read, so there is no group sending), a text
  without a picture is at most 160 characters, and with a picture at most
  2048 characters were documented (326 measured, 2026-12-19); pictures travel
  inside the request. "Sent" means voip.ms took the message, not that it
  arrived; a refusal gives no reason, so the app shows its own sentence for
  why it refused, and a send with no answer is shown as not confirmed and is
  never repeated by itself.
- "Sent" is shown when voip.ms accepted the message, "delivered" only when
  voip.ms reports a handset receipt. Its first word is often "undelivered",
  which it corrects later. So that is shown as "not confirmed" with voip.ms's
  word, without a retry, and as failed when it still says so 15 minutes after
  the send. A later handset receipt wins. Only "retry" by the person sends such
  a message again.
- A `message.finalized` alert is stored, then acknowledged, and applied once. A
  failure in it follows the same 15 minute rule as the list, because no real
  one was recorded yet: nothing shows that voip.ms never corrects it.
- A retry is a new message at voip.ms. Reports about the earlier try are not
  applied to it.
- Every message has its own reference. When an answer is lost, the same
  reference is sent again and the relay looks in voip.ms's list instead of
  sending twice. If voip.ms never lists it, the state is "unknown".

## 4. Display

One conversation per line and number, however the number is written. A long text
is one bubble. A picture that did not arrive shows "tap to retry". Separate
incoming SMS are not joined: nothing in them proves that they belong together.

voip.ms posts name only the receiving number: measured 2026-12-23 with one
group message to three lines, each post carried no group or other recipients,
so the app shows a group message as a private one-to-one message.

With the webhook mailbox (ntfy) on, voip.ms gives a short text twice: by SIP and
to the mailbox. The two copies share no id, so the app pairs them one to one
(`SmsCopies`): same line, sender and text, with the SIP copy at most 10 minutes
after voip.ms got the text (2 minutes before it, for a wrong phone clock). The
first copy is shown at once, the second is only noted on it. A paired text is
never used again, so two equal texts stay two. When in doubt the text is shown
twice. MMS are not paired: voip.ms gives them to no SIP line. A line with a
relay and a mailbox reads both; there the message number is the same.

## Limits

voip.ms: 3 files and about 1.2 MB per message, and (its wiki) 100 API messages
a day unless support raises it. The relay speaks HTTPS; the app accepts a public
certificate or exactly one pinned certificate. Pictures must be uploaded
inside the request: voip.ms loses pictures that are given to it as a link. The
relay keeps the texts it has passed on in its own database file; protect that
file like the messages themselves.

## Steve's SMS rule acceptance cases (#738, 2026-12-21)

Duplicate suppression is invisible to recipients: outgoing bodies go out exactly
as typed (no IDs, markers, tracking codes or hidden characters anywhere;
dedup marking is never the SIP-split counter-join, which stays visible and
separate). Provider-assigned inbound IDs are stored privately, scoped
provider/account/line, across app restarts and reboots. A repeated event with
the same ID and a changed timestamp: acknowledge only, no second message, no
second notification. Identical text with a different ID is a legitimate new
message; never dedup by text alone.

Acceptance cases: (1) outgoing body byte-identical to typed; (2) same inbound
ID replayed with new received_at, also after restart+reboot -> one message, one
notification; (3) same text, different ID -> two messages; (4) same ID on a
different line/account -> not a duplicate.
