# #755 fault 1 — belle-sip DNS-reusability answer-loss: experiment record (off-phone, public)

Refs #755 only. Settled by experiment exactly the chain claimed in issue comment 8157638344 (28 Dec 16:55Z).

## Claim

Before the first answer to an incoming text (MESSAGE) or call (INVITE) the SIP library may resolve the provider name again; if the current server is not in the new DNS answer it closes the live connection and the answer is lost (RFC 3261 18.2.2: the answer must go over the connection the request came in on).

## Harness (off-phone, no phones)

- belle-sip as vendored in linphone-sdk tag 5.5.52 (`belle-sip/` subtree; project VERSION string 5.5.0, tree 5.5.46+), built natively on a builder container together with its vendored bctoolbox/belr. Log wording verified byte-identical beforehand in the pinned `linphone-sdk-android-5.5.52.aar` `jni/x86_64/liblinphone.so` strings:
  - `channel[%p]: DNS resolution returned the currently used address, continue using it`
  - `channel[%p]: DNS resolution returned an address different than the one being used, reconnect to the new address`
- TCP SIP server on TWO addresses: sender instance on 127.0.0.1:5060 (addr1), second instance on 127.0.0.2:5060 (addr2), separate processes.
- Lab DNS name `lab.example`, TTL 5 s, answer changes addr1 -> addr2-only after the lifetime ran out, before the next REGISTER (client registers once; refresh REGISTER only 30 s later, outside the measured window except failover tests).
- One MESSAGE and one INVITE (separate runs, fresh registration each) sent by the sender on the REGISTER connection after the DNS lifetime ran out and before the next REGISTER.
- Capture: the library's own log line, and whether 200 (MESSAGE) / 100 Trying + 180 Ringing (INVITE) arrive at the sender on addr1.

## RED without fix (evidence `evred/`)

- MESSAGE: library log `DNS resolution returned an address different than the one being used, reconnect to the new address` at first answer; live channel closed + reconnect to 127.0.0.2; sender on addr1 never receives the 200 OK (connection closed by peer, no RESP in sender log); the 200 Ok arrived at the addr2 instance and was dropped there (wrong-server RECV).
- INVITE: same log line at first answer (the 100 Trying path inside `belle_sip_provider_create_server_transaction`); sender on addr1 never receives 100 Trying / 180 Ringing; both arrived at the addr2 instance and were dropped; sender eventually got a late 503 ~16 s later on a new connection (ist call-repair timer 32*T1) — the call failed.
- CONTROL fixed DNS answer: `continue using it`, no reconnect, 200 / 100 / 180 all arrive at the sender on addr1.

## GREEN with smallest fix candidate B (keep server while connection works)

Patch: `linphone-patch/belle-sip-dnsreuse-candidate.patch` (belle-sip `channel.c`/`channel.h`). In `channel_res_done`, when the re-resolved answer no longer contains the server in use but the channel was READY at re-resolve start AND a message was received on it within the last 15 s, keep using it instead of close+reconnect; the keep branch owns the old resolver results (`resolver_results_keep`, released in `channel_destroy`) so `current_peer` never dangles after the old results are unreffed. Dead/failed channels (state != READY at re-resolve start, or no recv > 15 s) keep the original close+reconnect failover.

- redmsg/redinv turn green: sender receives 200 / 100+180 on the original connection; library logs `...different than the one being used, but the connection works, continue using it`; nothing reaches addr2; no late 503 in redinv.
- control unchanged green.
- Dead-connection failover NOT broken: kill -9 serverA -> refresh REGISTER failed over to addr2 serverB, 200 OK REGISTER received; SIGSTOP-frozen serverA (silently dead, socket alive, no responses) -> recency guard releases the keep after >15 s no recv, reconnect wording, failover to serverB 200 OK REGISTER received.
- Second-use (refresh REGISTER after a keep) now logs normal `continue using the currently used address` (old results kept alive) instead of the UAF-induced wrong wording.

Independent review round 1: PROVEN (red/control/fix-green) with caveats (UAF, silent-dead unexercised, stale control serverblog packaging) — all fixed and re-reviewed round 2: proven-with-revised-fix.

## Limits

Two loopback server instances, TCP only, DNS TTL 5 s, SRV disabled in the test client, single REGISTER before the window, 15 s recency threshold arbitrary, keep branch does not re-derive SRV `current_peer_cname` from the kept old list. TLS/SRV/reordered-answer cases not tested.
