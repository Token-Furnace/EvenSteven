# Long texts and pictures on a voip.ms line (issue #42)

voip.ms turns every incoming text over 160 characters, and every picture, into
MMS. It offers MMS by email, phone forward, URL callback, webhook, SMPP, its
portal and its API. It does not offer it over SIP, so a SIP line never sees
these messages. This page says how EvenSteven gets them.

## 1. Where the voip.ms login lives (the owner decides before anything else ships)

The API has one password for the whole account: numbers, routing, balance.
It only answers addresses on an allowlist. We found no documented restricted
password, for example for one number or for messages only.

| Choice | Good | Bad |
|---|---|---|
| a. API login in the app | no server | a lost or hacked phone gives away the whole account; a phone's address changes all the time, so the allowlist would have to be opened to everybody |
| b. Relay at home holds the login | the phone holds a token that only opens messages of one number; the allowlist stays at one address; the token can be replaced without touching voip.ms | a small always-on computer is needed |
| c. Callback into the same relay | new messages are known at once, without asking; receiving alone needs no API login anywhere | the relay must be reachable from the internet; sending still needs the API login on the relay |

**Recommendation: b, with c added as the trigger. Never a.** In plain words:
losing the phone must not mean losing the phone company account.

## 2. Receiving

| Delivery by voip.ms | Verdict |
|---|---|
| API list (`getMMS`) | used now; complete, also for messages missed while offline |
| URL callback, webhook | next step: wakes the relay, which wakes the app through the existing push path |
| Email | works today for people, but the app would need a mailbox login; not used |
| Phone forward, SMPP | another phone or a business service; not used |

- The relay asks voip.ms when the app asks, at most every 15 seconds. The app
  asks when it opens, when the network returns, on a push wake, and each minute
  while it runs. It holds no wake lock, so without push a message can wait in
  deep sleep until the phone wakes.
- No duplicates: the relay takes messages only from voip.ms's MMS list. Texts
  that also go to SIP are never in it. Each message has voip.ms's own number and is stored once.
- Missed while offline: the relay keeps an ordered list; the app continues from
  the last position it has stored.

## 3. Sending

- Up to 160 characters (70 with letters or emoji outside the basic SMS set):
  SIP MESSAGE, as before. Longer, up to 2048, and pictures: MMS. Without a
  relay a long text goes over SIP, and voip.ms splits it into several texts.
- MMS only goes to North American phone numbers, never to extensions.
- "Sent" is shown when voip.ms accepted the message, "delivered" only when
  voip.ms reports a handset receipt. Its first word is often "undelivered",
  which it corrects later, so that is shown as sent, not as failed.
- Every message has its own reference. When an answer is lost, the same
  reference is sent again and the relay looks in voip.ms's list instead of
  sending twice. If voip.ms never lists it, the state is "unknown".

## 4. Display

One conversation per line and number, however the number is written. A long text
is one bubble. A picture that did not arrive shows "tap to retry". Separate
incoming SMS are not joined: nothing in them proves that they belong together.

## Limits

voip.ms: 3 files and about 1.2 MB per message, and (its wiki) 100 API messages
a day unless support raises it. The relay speaks HTTPS; the app accepts a public
certificate or exactly one pinned certificate. Pictures must be uploaded
inside the request: voip.ms loses pictures that are given to it as a link. The
relay keeps the texts it has passed on in its own database file; protect that
file like the messages themselves.
