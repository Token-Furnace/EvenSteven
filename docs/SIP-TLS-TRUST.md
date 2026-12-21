# SIP TLS trust

EvenSteven verifies every SIP-over-TLS server: the certificate chain must reach a
trusted root and the certificate must name the server. Verification is never
turned off. We do not know which VoIP provider a user will pick, so the root list
has to stay current with every public CA. This page describes where the roots come
from, how they are kept fresh and the check that every release must pass.

## Where the roots come from

`SipTrustStore` (`app/src/main/java/org/evensteven/phone/sip/SipTrustStore.kt`)
writes one PEM file, `<filesDir>/sip-trust/roots.pem`, each time an engine
starts. Both engines load that file:

- Linphone/belle-sip (mbedTLS) through `core.setRootCa(...)`.
- baresip (OpenSSL): the JNI shim sets `sip.cafile` to that file and keeps
  `verify_server` on. Without the file, TLS fails closed. Libre verifies the
  certificate hostname against the dialed connection host
  (`tls_set_verify_server(host)`), and the Kotlin port refuses direct-TLS
  accounts whose `tlsServerName` differs from the dialed route host before
  any native call (issue #51), so the verified name is always the intended
  route host. The SOCKS+TURN loopback leg is plaintext TCP to the in-process
  plugin, which verifies the remote TLS itself.

The file joins these sources and removes duplicates:

1. **Android system CA store** (`AndroidCAStore`, `system:` entries). On Android
   14 and later, Google updates this store through Mainline (Conscrypt), so new
   public roots can arrive without an app release.
2. **Bundled Mozilla root list**: `app/src/main/assets/ca/mozilla-cacert.pem`,
   curl's copy of Mozilla's list, pinned by sha256 in
   `app/src/main/assets/ca/BUNDLE-INFO.json`. It covers phones whose system store
   is older than the provider's CA.
3. **Supplement**: `app/src/main/assets/ca/supplement.pem` holds roots that CAs
   already issue from but Mozilla has not shipped yet. Today this is Let's
   Encrypt's ISRG Root YR and Root YE. A root is only added when its cross-sign
   verifies under a root already in the Mozilla list and has the same public key.
   The update script removes a root from the supplement as soon as Mozilla ships it.
4. **Lab CA (debug builds only)**: `filesDir/sip-lab-ca.pem`. It is added to the
   list. It never replaces the list. Replacing the list made every public provider
   fail on 2026-12-18.

### User-installed CAs are not trusted

Certificates that a user, a device policy app or a prompt installed (`user:`
entries in `AndroidCAStore`) are left out on purpose. This matches Android's
default Network Security Config for apps that target API 24 or later. A
user-installed CA could otherwise read SIP passwords and call metadata. A user who
runs a private PBX with its own CA needs a per-account CA setting. That setting
does not exist yet.

## Keeping the bundle fresh

```sh
python3 -I scripts/update-ca-bundle.py --dry-run   # build in a temp folder and diff, no writes
python3 -I scripts/update-ca-bundle.py             # update assets/ca/ and BUNDLE-INFO.json
python3 -I scripts/check_ca_bundle.py              # offline freshness gate
python3 -I scripts/check_ca_bundle.py --online     # also compare with the latest Mozilla list
```

The update script accepts `cacert.pem` only when it matches the sha256 that curl
publishes next to it. The supplement roots are checked as described above.
Commit the three files the script writes, then run the app test
`SipTrustStoreTest` (it checks the pinned hashes and verifies the captured voip.ms
chain).

`check_ca_bundle.py` fails when:

- a bundled file no longer matches its sha256 in `BUNDLE-INFO.json`;
- the Mozilla snapshot is older than `max_age_days` (90);
- a supplement root is unpinned, does not parse or has expired;
- with `--online`, the pinned list differs from the latest curl.se copy.

Exit codes: 0 ok, 1 check failed, 3 `--online` could not reach curl.se.

## Multi-provider check

`scripts/sip_tls_provider_check.py` connects to every endpoint in
`scripts/sip-tls-endpoints.json`. It verifies the chain and the hostname (with SNI)
using only the bundled roots, so a gap in our bundle cannot hide behind the CI
host's own store. Python's `ssl` module uses OpenSSL, as baresip does. mbedTLS
(Linphone) builds the same chains from the same roots.

- `OK`: the chain and the hostname verified.
- `WARN`: a network problem (DNS, refused, timeout). This is not a trust failure.
- `ERROR`: certificate verification failed. The job fails.

Exit codes: 0 no errors, 1 at least one error, 2 no endpoint reachable (no evidence).
To add a provider, add an entry to `sip-tls-endpoints.json` (provider, host,
port, notes). Only add hosts that you have confirmed answer TLS on that port.

## CI and the release gate

- On every PR and push, `build-and-test` runs `check_ca_bundle.py` offline. CI
  fails when the bundle is more than 90 days old.
- The `sip-tls-trust` job runs `check_ca_bundle.py --online` and
  `sip_tls_provider_check.py`. It runs weekly, on manual dispatch and on every
  release tag. A network failure only gives a warning. A trust failure fails the
  job.
- Release checklist (docs/RELEASING.md, section 4): the `sip-tls-trust` job is
  green for the release commit, or both scripts were run locally with exit 0 and
  their output is attached to the release issue.
