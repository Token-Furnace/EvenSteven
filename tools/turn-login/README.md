# TURN logins for your own phones (#53)

A Cloudflare TURN key makes short-lived logins and must never be inside an app. This small
Cloudflare Pages Function keeps the key and gives a known phone a login that lasts 4 hours.
It runs on Cloudflare's free plan. It is for your own phones, not a public service.

**TURN traffic itself is billed** after the monthly free amount (see
[Cloudflare's prices](https://developers.cloudflare.com/realtime/turn/faq/)), and Cloudflare has
no spending cap for it. A stolen device token can use that traffic until you remove it.
Look at the TURN analytics now and then; usage is listed by device name.

`POST /v1/turn` with `Authorization: Bearer <device token>` answers
`{"username", "credential", "ttl"}` (seconds), or 401 `not_allowed`, 429 `rate_limited`,
502 `provider`, 503 `unavailable`.

- One token per phone, `<name>.<43 characters>`. Cloudflare stores only its SHA-256.
- 12 logins an hour per phone. The count is approximate: it is kept per Cloudflare location.
- The function writes no logs.

## Set up

Needs a Cloudflare API token with *Pages: Edit*, in `CLOUDFLARE_API_TOKEN`, and
`CLOUDFLARE_ACCOUNT_ID`. `secret put` asks for the value, or reads it from standard input;
never put a value on the command line.

```
npx wrangler pages project create PROJECT --production-branch main
npx wrangler pages secret put TURN_KEY_ID --project-name PROJECT
npx wrangler pages secret put TURN_KEY_SECRET --project-name PROJECT
npx wrangler pages secret put PUBLIC_HOST --project-name PROJECT      # PROJECT.pages.dev
npx wrangler pages secret put DEVICE_PHONE1 --project-name PROJECT    # hash of phone1's token
npx wrangler pages deploy public --project-name PROJECT --branch main
```

A token and its hash, for a phone called `phone1` (lowercase letters and digits):

```
token="phone1.$(head -c 32 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n')"
printf %s "$token" | sha256sum | cut -d' ' -f1
```

In the app: the line's network path "SOCKS5 + TURN", server `turn.cloudflare.com`, port 443, TLS,
TURN username `https://PROJECT.pages.dev/v1/turn`, TURN password the device token. The app renews
the login once an hour, so a call starts with about 3 hours or more left. A call that outlasts its
login loses its audio.

## Remove a phone

```
npx wrangler pages secret delete DEVICE_PHONE1 --project-name PROJECT
npx wrangler pages deploy public --project-name PROJECT --branch main
```

The second line is needed: secrets apply from the next deployment. A login the phone already has
works until it expires, at most 4 hours. Older deployments refuse every call (`PUBLIC_HOST`).

## Test

`npm test` (Node 22 or newer). No Cloudflare account is needed.
