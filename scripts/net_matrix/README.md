# EvenSteven Network-Path Emulator Test Matrix (issue #481)

Reusable, pure-Python 3 standard-library harness covering both SIP engines
(`linphone`, `baresip`) across `{tailnet-only, socks-turn-only, both}`:

- Egress leak capture + pure-stdlib pcap/pcapng audit (`scripts/net_matrix/pcap_audit.py`)
- Eduroam-like TCP-443-only firewall inside a per-emulator `ip netns` (`scripts/net_matrix/emu_net.py`)
- Wi-Fi <-> LTE handoff emulation (expect fresh TURN allocation + re-INVITE + RX/TX > 0)
- Failure cases: wrong SOCKS creds, SOCKS down mid-call, TURN refused, captive portal
- Loopback peer refusal probe (`#475`) and simultaneous dual-path calls (`#52`/`#53`)
- Controlled synthetic peers (`scripts/net_matrix/synthetic_peers.py`) with zero committed secrets

## Run Unit Tests (CI)

```bash
python3 -m unittest scripts/test_net_matrix.py scripts/test_net_matrix_peers.py -v
```

## Print One Command Per Cell

```bash
python3 -m scripts.net_matrix.matrix --commands --mode synthetic
python3 -m scripts.net_matrix.matrix --commands --mode live
```

## Audit Any Capture File

```bash
python3 -m scripts.net_matrix.pcap_audit egress.pcap \
  --source-ip 10.99.138.2 \
  --allow-socks <SOCKS_IP>:443/tcp \
  --allow-turn <TURN_IP>:443/tcp \
  --ignore-link-local
```

Add `--tcp-443-only` for eduroam-like firewall cells or `--allow-tailnet 100.64.0.0/10`
when tailnet is bound.

## Live Credentials File Schema (Names Only — Never Commit Values)

Pass `--secrets-file /path/to/mode-0600.json`:

- `socks_host`, `socks_port`, `socks_user`, `socks_pass`
- `turn_host`, `turn_port`, `turn_user`, `turn_pass`, `turn_realm`
- `sip_domain`, `sip_port`, `sip_user`, `sip_pass`
- `tailnet_control_url`, `tailnet_auth_key`
- `ca_cert_path`

Values are loaded in memory only and masked by `redact_secrets()` in all diagnostics.

## Synthetic Peers (Standalone)

```bash
ES_SYNTH_SOCKS_PASS="<ephemeral-test-pass>" \
  python3 -m scripts.net_matrix.synthetic_peers --bind 10.99.138.1 --state-dir /tmp/es-synth
```

The SIP echo answers an SDES-SRTP offer with its own key and re-encrypts the echo, so an account
with mandatory SRTP gets real two-way media. `stats.json` shows `srtp_calls`, `srtp_auth_fail`,
`rtp_rx_packets`, `rtp_tx_packets` and `rtp_rx_peak` (loudest PCMU sample received, plain or SRTP).
`srtp_calls` counts Call-IDs, not new keys within a call. `rtp_invalid` counts what is not RTP and
packets that arrive when no call is up; neither is echoed. A call on hold is counted but not echoed.
All calls share one RTP port: several SRTP calls work at once (the key tells them apart), but run plain
RTP calls one at a time and not beside an SRTP call.
Faults while it runs: `touch STATE_DIR/kill-socks` drops all proxied connections once;
TURN Allocate is refused while `STATE_DIR/turn-refuse` exists.

## Batch Matrix Run / Dry-Run

```bash
python3 -m scripts.net_matrix.runner batch --mode synthetic --seat 138 --apk /path/to/es-debug.apk --dry-run --table
```

## Loopback Peer-Refused Cell (#475/#491)

Cells: `*__{tailnet-only,socks-turn-only}__loopback-peer-refused`.

What it proves (Android proof for #491): while the app's local relay is listening, a
second socket from a foreign UID (adb shell, UID 2000) connecting to `127.0.0.1:<relay_port>`
must be refused/closed before bytes reach upstream; a same-UID app control path must still be
allowed.

Evidence bundle (`--results-dir <dir>/<cell_id>/`): include `logcat.txt` plus `peer_probe.json`:

```json
{
  "refused": true,
  "detail": "foreign loopback probe closed/refused (RC=1)",
  "same_uid_allowed": true,
  "same_uid_detail": "same-UID probe connected and read SIP OPTIONS"
}
```

Verdict: `PASS` only when foreign probe is refused AND same-UID control is allowed.
`FAIL` if foreign probe gets a SIP response / is accepted, or same-UID control is refused.
`BLOCKED` if relay port not observed / probe evidence missing.

The probe command shape is `emu_net.probe_loopback_refusal(adb_bin, serial, port)` (adb shell,
non-app UID 2000, toybox nc). The same-UID control probe is app-side (run-as / instrumentation)
and must be captured by the emulator lane as evidence.

## Honest Verdict Rules

- `PASS`: acceptance checks satisfied (RX and TX > 0, clean pcap, or fault really triggered + offline with reason + zero direct leaks).
- `FAIL`: leak detected, zero/one-way media, missing re-INVITE / fresh TURN alloc on handoff, foreign loopback socket accepted, same-UID loopback control refused, or unexpected `Registration Ok` under a fault.
- `BLOCKED`: prerequisite missing (e.g. `libbaresip.so` absent from APK, live SOCKS/TURN server not provisioned, relay port/probe evidence missing, or build refused by an unimplemented capability gate before exercising the fault).

## Clean Emulator Egress Tip

On `google_apis` AVDs, disable and force-stop background Google packages (`com.google.android.gms`, `com.android.vending`, `com.google.android.gsf`, `com.google.android.googlequicksearchbox`) and turn off `private_dns_mode`, `captive_portal_mode`, and `auto_time` before starting `tcpdump` so GMS traffic does not pollute per-cell leak audits.
