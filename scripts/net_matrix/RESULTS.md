# #481 Emulator Network-Path Matrix — Executed-Results Evidence

Sanitized evidence snapshot committed per #481 acceptance ("results table
posted on the board and committed as sanitized evidence"). One row per cell
in `scripts/net_matrix/matrix.py:build_matrix()` (46 cells: 34 #481 cells
plus 12 #598 wrong-clock cells appended 2026-12-20, NOT-RUN until their
VM136 live legs execute), in matrix order.
Status vocabulary: `PASS`, `FAIL`, `BLOCKED`, `NOT-RUN`.

Latest-run-wins: where a cell ran more than once on VM138, the row carries
the newest run's status; earlier superseded runs are cited in the source
notes, not the table. Source runs (issue #481 comments):

- Run 1 (gate-refusal era): comment 7851411525
- Run 2 (arm64-on-x86_64 Berberis SIGILL): comment 7851724516
- Run 3 (native x86_64 bridge, PR #472): comment 7852281177
- Run 4 (native x86_64 bridge, PR #53 stack): comment 7853404766
- Run 5 (baresip x17 re-execution, 2026-12-20, issues-b): documented commands with real store APK b5eef304-debug-x86_64 vc124 (signer 2f1b2e35 builder-debug); all 17 baresip cells preflight-BLOCKED fail-closed (libbaresip.so absent in 11/11 store x86_64 APKs checked, pending #44/#21), zero leaks by construction; secondary binding-infra blockers named per cell; sanitized per-cell result.json committed under results-baresip-20261220/. Live-emulator logcat capture of the dlopen failure remains owed when a slot frees (capture-only; preflight blocks first).

Environment for runs 3–4: VM138, Android 36 `google_apis` x86_64, isolated
`es-emu-138` netns, SOCKS5+TLS on `10.99.138.1:443`. Honest gaps: `INVITE`
stage was ANR-dialog-blocked in run 4 (cells marked FAIL/BLOCKED for that
reason are signaling-proven only, media unproven); all baresip cells remain
BLOCKED because `libbaresip.so` is not bundled in the APK (fail-closed, zero
fallback, zero leaks). Cells with no live run yet are `NOT-RUN`, never
inferred.

| Cell ID | Engine | Binding | Scenario | Status | RX/TX | Leaks | Reason / Evidence |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `linphone__tailnet-only__baseline-call` | linphone | tailnet-only | baseline-call | **NOT-RUN** | - | - | No live run recorded yet; synthetic-only coverage in CI unit tests |
| `linphone__socks-turn-only__baseline-call` | linphone | socks-turn-only | baseline-call | **NOT-RUN** | - | - | Registration over SOCKS proven in tcp443-only cells below; full baseline call (INVITE+RTP) not yet completed live (run 4 INVITE ANR-blocked) |
| `linphone__both__baseline-call` | linphone | both | baseline-call | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__socks-turn-only__tcp443-only` | linphone | socks-turn-only | tcp443-only | **FAIL** | 0/0 | 2–8 | Signaling PASS (Registration Ok 0.73s, 18/18 app pkts to :443; residual system Google pkts); INVITE blocked by transient ANR dialogs — run 4, comment 7853404766 |
| `linphone__both__tcp443-only` | linphone | both | tcp443-only | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__tailnet-only__wifi-lte-handoff` | linphone | tailnet-only | wifi-lte-handoff | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__socks-turn-only__wifi-lte-handoff` | linphone | socks-turn-only | wifi-lte-handoff | **BLOCKED** | - | - | Baseline call did not establish INVITE (ANR dialog covered line picker) — run 4, comment 7853404766 |
| `linphone__both__wifi-lte-handoff` | linphone | both | wifi-lte-handoff | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__socks-turn-only__wrong-socks-creds` | linphone | socks-turn-only | wrong-socks-creds | **PASS** | - | 0 | socks_auth_fail (6 attempts, backoff), reg_leak=False, 0 leaks — run 4, comment 7853404766 |
| `linphone__socks-turn-only__socks-down-mid-call` | linphone | socks-turn-only | socks-down-mid-call | **PASS** | - | 0 | killed_tunnels=2..4, direct_sip=0, 0 leaks — run 4, comment 7853404766 |
| `linphone__socks-turn-only__turn-refused` | linphone | socks-turn-only | turn-refused | **FAIL** | 0/0 | 0–5 | Registration Ok (20/20 app pkts allowed); turn_refused_403 unobserved because ANR dialog blocked INVITE; 0 direct RTP — run 4, comment 7853404766 |
| `linphone__tailnet-only__captive-portal` | linphone | tailnet-only | captive-portal | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__socks-turn-only__captive-portal` | linphone | socks-turn-only | captive-portal | **FAIL** | - | 0 | server_reg=False, false_online_notif=True (confirms #492: Refreshing 503 mapped to REGISTERED), 0 leaks — run 4, comment 7853404766 |
| `linphone__both__captive-portal` | linphone | both | captive-portal | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__tailnet-only__loopback-peer-refused` | linphone | tailnet-only | loopback-peer-refused | **NOT-RUN** | - | - | No live run recorded yet |
| `linphone__socks-turn-only__loopback-peer-refused` | linphone | socks-turn-only | loopback-peer-refused | **PASS** | - | - | Foreign loopback probe refused (empty read); same-UID enforcement still open (#491) — run 4, comment 7853404766 |
| `linphone__both__simultaneous-dual-path` | linphone | both | simultaneous-dual-path | **NOT-RUN** | - | - | No live run recorded yet |
| `baresip__tailnet-only__baseline-call` | baresip | tailnet-only | baseline-call | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: tailnet auth not provisioned for emulator; evidence: results-baresip-20261220/baresip__tailnet-only__baseline-call.json |
| `baresip__socks-turn-only__baseline-call` | baresip | socks-turn-only | baseline-call | **BLOCKED** | - | 0 | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__baseline-call.json |
| `baresip__both__baseline-call` | baresip | both | baseline-call | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: both bindings blocked (socks/turn hosts pending AGY-1/#472; tailnet auth not provisioned); evidence: results-baresip-20261220/baresip__both__baseline-call.json |
| `baresip__socks-turn-only__tcp443-only` | baresip | socks-turn-only | tcp443-only | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__tcp443-only.json |
| `baresip__both__tcp443-only` | baresip | both | tcp443-only | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: both bindings blocked (socks/turn hosts pending AGY-1/#472; tailnet auth not provisioned); evidence: results-baresip-20261220/baresip__both__tcp443-only.json |
| `baresip__tailnet-only__wifi-lte-handoff` | baresip | tailnet-only | wifi-lte-handoff | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: tailnet auth not provisioned for emulator; evidence: results-baresip-20261220/baresip__tailnet-only__wifi-lte-handoff.json |
| `baresip__socks-turn-only__wifi-lte-handoff` | baresip | socks-turn-only | wifi-lte-handoff | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__wifi-lte-handoff.json |
| `baresip__both__wifi-lte-handoff` | baresip | both | wifi-lte-handoff | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: both bindings blocked (socks/turn hosts pending AGY-1/#472; tailnet auth not provisioned); evidence: results-baresip-20261220/baresip__both__wifi-lte-handoff.json |
| `baresip__socks-turn-only__wrong-socks-creds` | baresip | socks-turn-only | wrong-socks-creds | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__wrong-socks-creds.json |
| `baresip__socks-turn-only__socks-down-mid-call` | baresip | socks-turn-only | socks-down-mid-call | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__socks-down-mid-call.json |
| `baresip__socks-turn-only__turn-refused` | baresip | socks-turn-only | turn-refused | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__turn-refused.json |
| `baresip__tailnet-only__captive-portal` | baresip | tailnet-only | captive-portal | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: tailnet auth not provisioned for emulator; evidence: results-baresip-20261220/baresip__tailnet-only__captive-portal.json |
| `baresip__socks-turn-only__captive-portal` | baresip | socks-turn-only | captive-portal | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__captive-portal.json |
| `baresip__both__captive-portal` | baresip | both | captive-portal | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: both bindings blocked (socks/turn hosts pending AGY-1/#472; tailnet auth not provisioned); evidence: results-baresip-20261220/baresip__both__captive-portal.json |
| `baresip__tailnet-only__loopback-peer-refused` | baresip | tailnet-only | loopback-peer-refused | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: tailnet auth not provisioned for emulator; evidence: results-baresip-20261220/baresip__tailnet-only__loopback-peer-refused.json |
| `baresip__socks-turn-only__loopback-peer-refused` | baresip | socks-turn-only | loopback-peer-refused | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: live socks_host/turn_host not supplied (pending AGY-1/#472); evidence: results-baresip-20261220/baresip__socks-turn-only__loopback-peer-refused.json |
| `baresip__both__simultaneous-dual-path` | baresip | both | simultaneous-dual-path | **BLOCKED** | - | - | libbaresip.so not bundled in APK (pending #44/#21) — executed 2026-12-20 via documented command @store b5eef304-debug-x86_64 vc124, preflight BLOCKED fail-closed, zero leaks by construction; secondary: both bindings blocked (socks/turn hosts pending AGY-1/#472; tailnet auth not provisioned); evidence: results-baresip-20261220/baresip__both__simultaneous-dual-path.json |

| `linphone__socks-turn-only__tls-surface-baseline` | linphone | socks-turn-only | tls-surface-baseline | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `linphone__socks-turn-only__tls-surface-minus-1yr` | linphone | socks-turn-only | tls-surface-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `linphone__socks-turn-only__turn-login-plus-1d` | linphone | socks-turn-only | turn-login-plus-1d | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `linphone__socks-turn-only__turn-login-minus-1yr` | linphone | socks-turn-only | turn-login-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `linphone__tailnet-only__tsnet-skew-plus-1d` | linphone | tailnet-only | tsnet-skew-plus-1d | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `linphone__tailnet-only__tsnet-skew-minus-1yr` | linphone | tailnet-only | tsnet-skew-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__socks-turn-only__tls-surface-baseline` | baresip | socks-turn-only | tls-surface-baseline | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__socks-turn-only__tls-surface-minus-1yr` | baresip | socks-turn-only | tls-surface-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__socks-turn-only__turn-login-plus-1d` | baresip | socks-turn-only | turn-login-plus-1d | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__socks-turn-only__turn-login-minus-1yr` | baresip | socks-turn-only | turn-login-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__tailnet-only__tsnet-skew-plus-1d` | baresip | tailnet-only | tsnet-skew-plus-1d | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |
| `baresip__tailnet-only__tsnet-skew-minus-1yr` | baresip | tailnet-only | tsnet-skew-minus-1yr | **NOT-RUN** | - | - | #598 clock cell added 2026-12-20; dry-run plan verified only, no live run yet |

## Follow-up bugs filed from these runs

- #491: loopback relay peer check is IP-only (`peerIsLoopback` in
  `tailscale-bridge/sip_relay.go`); same-UID enforcement still open even
  though the foreign-UID probe is refused in the latest run.
- #492: `LinphoneEngine` maps Refreshing 503 unconditionally to REGISTERED
  (false SIP Online under captive portal); confirmed again in run 4.
