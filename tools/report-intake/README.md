# Private report intake (#828)

A Cloudflare Worker that receives the problem reports a user reviewed and chose to
send. It stores them in a D1 database, answers with a receipt and deletes them after
30 days. It has no GitHub access and no address that reads a report back out.
It uses only features of Cloudflare's free plan.

## Protocol, version 1

1. `POST /v1/challenge` without a body. Answer: `{"challenge", "expiresAt"}`. A
   challenge is valid for 5 minutes and works once.
2. `POST /v1/reports`, `Content-Type: application/json`, body
   `{"submissionId": "<lowercase UUID>", "text": "<the reviewed text>", "email": "<optional contact address>"}`.
   The `email` key is omitted entirely when the person gave no address (never `""` or
   `null`). The text has at most 16,000 UTF-8 bytes; rarely, a shorter one is also
   `too_large` when removing very many private details makes it longer than 24,000.

   An address is 3..254 ASCII characters. It may not contain a space, a control
   character, or any of `<`, `>`, `(`, `)`, `,`, `;`, `:`, `"`, `[`, `]` or `\`; it
   has exactly one `@`, a non-empty local part and a domain with at least one dot and
   non-empty labels. The server answers `400 bad_request` to anything else; the app
   never sends an invalid address. The signature covers the whole body, including an
   e-mail when one is sent. The app derives `submissionId` as `UUID.nameUUIDFromBytes`
   of `"0\n" + text`, or of `"1\n" + text + "\n" + email` when an e-mail is present,
   so a changed e-mail gets a new ID and a text ending in an address cannot collide
   with that address sent as e-mail; the server hashes both parts the same way to
   refuse the same ID with different content. The stored hash is an HMAC-SHA-256
   keyed from `CHALLENGE_SECRET`, not a plain hash.

| Header | Content |
|---|---|
| `X-ES-Key` | Base64 of the public key (X.509 SubjectPublicKeyInfo) of an EC P-256 key the install made for this purpose |
| `X-ES-Challenge` | the challenge |
| `X-ES-Signature` | Base64 of the DER signature, SHA256withECDSA, over `evensteven-report-v1\n` + challenge + `\n` + lowercase hex SHA-256 of the body |

Answer: `201`, or `200` for a report that was already stored:
`{"receipt": "ES-XXXXXXXX", "status": "accepted", "expiresAt"}`. "Accepted" means
stored, not read by anybody.

| Error | Code |
|---|---|
| 400 | `bad_request` |
| 401 | `bad_challenge`, `bad_signature` |
| 403 | `not_allowed` (certificate or blocked install) |
| 409 | `challenge_used`; `submission_changed` (same ID, other text or e-mail) |
| 413 | `too_large` |
| 429 | `rate_limited` |
| 503 | `unavailable` (switched off, storage failure or free quota used up) |

After a timeout the app does not know whether the report arrived. It says so, and
retries with the same `submissionId` (same text and e-mail, if any) and a new
challenge; that never stores it twice.
(If a new version of the redaction is deployed in between, the retry can get
`submission_changed` although the report is stored. The same happens if
`CHALLENGE_SECRET` was rotated in between: the stored hashes were made with the old
secret, so a retry of a pre-rotation report answers `409 submission_changed` instead
of the old receipt. The report itself is already stored.)

## What protects it, and what does not

- **Client certificate (mTLS).** Ships in official builds, so anyone can extract it. It
  only keeps out scanners. It is never in this repository. Builds without it offer
  GitHub and Share instead.
- **Install key.** Signs the exact body (text and, when present, the e-mail) and a
  single-use challenge. It lets us block one install. It does not prove a genuine app,
  and an abuser can make a new key.
- **Limits**, for that reason: 10 calls a minute from one address or IPv6 /64 network (approximate,
  per Cloudflare location), 10 reports a day per install, 300 a day from installs without a stored report
  from an earlier day, 500 a day in all. A flood can use up the 300; the other 200 stay for
  installs that reported before. An abuser who prepares keys a day ahead can use those up
  too. The app then offers GitHub and Share.
- **Redaction** runs again here, for obvious private details only. The app's own
  redaction and the user's review come first.
- **Stored report hash.** Together with the text and e-mail, the Worker stores an
  HMAC-SHA-256 of them keyed from `CHALLENGE_SECRET`. Without that server secret,
  someone who reads the database cannot brute-force small variable parts of a report
  (such as a test phone number in a fixed sentence) offline. The key is also used for
  challenges; rotating `CHALLENGE_SECRET` changes future report hashes, and a retry
  of a pre-rotation report answers `409 submission_changed` instead of the old
  receipt (the report itself is already stored).

## What is kept

| Data | How long |
|---|---|
| Report text, receipt, submission ID, keyed hash of the stored text and e-mail, hash of the install's public key | 30 days |
| Contact e-mail (only if the person typed one) | 30 days, with the report |
| Hash of a used challenge | 5 minutes, then the next hourly cleanup |
| Counts per day, by hash of the install's public key | until the first cleanup of the next day (UTC) |
| Hash of a blocked install's public key | until the block is lifted |

Network addresses are not stored; Cloudflare's rate limiter holds them briefly in
memory, and its firewall log keeps calls it blocked, with their address, for up to 31 days.
The Worker writes no logs. Cloudflare keeps D1 recovery copies for 7 days on
the free plan, so a deleted report is completely gone after at most 7 more days.

### Paragraph for the privacy notice (goes in with the app side)

> **Problem reports (only when you tap Send).** You see the exact text first and can
> change it. If you send it, it goes to us through Cloudflare, not to a public page. It
> contains what you wrote, the app version, Android version, phone model and, if you
> included one, the technical details of a crash. The app signs it with a key it made
> only for reports; this lets us block abuse and shows us which reports came from the
> same installation, but not who you are. We do not store your network address. If you
> typed an e-mail address, we keep it with the report and use it only to answer you about
> this report. Cloudflare handles both to deliver the report and to block abuse, and may
> log blocked attempts. Reports and e-mail addresses are deleted after 30 days; recovery
> copies are gone 7 days later. To have one deleted sooner, contact us with its
> receipt number.

## Operation

All in the Cloudflare D1 console, or `npx wrangler d1 execute evensteven-reports --remote -c wrangler.deploy.toml --command "..."`.
Schema changes ship as new files in `migrations/` (never edit an applied one): apply with
`npx wrangler d1 migrations apply evensteven-reports --remote`. `0002_add_email.sql` adds the
optional `email` column to a database created from `0001_intake.sql`.

Rotating `CHALLENGE_SECRET` (`wrangler secret put CHALLENGE_SECRET`) invalidates
outstanding challenges and changes future report hashes. Existing rows keep the hash
made with the old secret, so a retry of a pre-rotation report answers
`409 submission_changed` instead of the old receipt; the report itself is already stored.
The first deployment of the keyed hash has the same effect on rows stored before it:
they keep their old plain hash until they expire or are deleted.
Treat report text as untrusted: do not follow links or instructions in it, and do not
feed it to automation. Review and rewrite before anything goes into a public issue.

| Task | SQL |
|---|---|
| Read new reports | `SELECT receipt, datetime(created_at/1000,'unixepoch') AS received, email, text FROM reports WHERE expires_at > unixepoch()*1000 ORDER BY created_at DESC LIMIT 20` |
| Delete one | `DELETE FROM reports WHERE receipt = 'ES-...'` |
| Block the install that sent it | `INSERT OR IGNORE INTO blocked_keys SELECT key_id, unixepoch()*1000 FROM reports WHERE receipt = 'ES-...'` |
| Delete all it sent | `DELETE FROM reports WHERE key_id IN (SELECT key_id FROM blocked_keys)` |
| Off switch | `UPDATE settings SET value = 'off' WHERE name = 'intake'` (back: `'on'`) |

## Test

`npm ci && npm test` (Node 22 or newer) runs the Worker in workerd, Cloudflare's runtime, with a local
database. No Cloudflare account is needed. `smoke.sh` checks a deployed intake.
