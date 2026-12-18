# Privacy AC3 cross-check checklist (issue #4)

Owner decision 2026-12-18: the public policy at
<https://www.aitokenfurnace.com/projects/evensteven/privacy/> is the source
of truth; `PRIVACY.md` and the in-app notice (`docs/PRIVACY-NOTICE-DRAFT.md`
≡ `app/src/main/res/raw/privacy_notice.txt`) mirror it. This checklist is
the AC3 record: compare the policy against a clean install and each optional
feature, and record discrepancies for the Play Data safety form.

**Executor:** device lane (clean installs + role grants need handsets).
**Verifier:** release lane (checks returned evidence against the notice;
closes #4 only when every row is recorded, with a different-model check).

## Cells (one row per build × feature state)

| # | Build (commit/sha + variant) | State | Observed (evidence file) | Matches notice? | Data-safety discrepancy to record |
|---|---|---|---|---|---|
| 1 | | Clean install, no accounts, no permissions granted | | | |
| 2 | | Default phone role granted, no SIP account | | | |
| 3 | | SIP account added (local PBX test account), registration on/off | | | |
| 4 | | Embedded Tailscale ON (hosted control plane) | | | |
| 5 | | Embedded Tailscale ON (self-hosted/Headscale-style URL) | | | |
| 6 | | Push ON — UnifiedPush distributor | | | |
| 7 | | Push ON — direct ntfy (default `ntfy.sh` and custom server) | | | |
| 8 | | SIP relay/SOCKS5 proxy configured on an account | | | |
| 9 | | TURN/relay-only policy selected (expect refusal, no endpoint) | | | |
| 10 | | Call-screening role granted; rules on (saved/unsaved/blocked/withheld) | | | |
| 11 | | Recording consent ON + explicit tap during a SIP call | | | |
| 12 | `smsRoleProof` build, default-SMS role granted (`-PsmsRoleProof=true`) | SMS received (single + multipart), sent, MMS descriptor only | | | |
| 13 | Release build (no proof flavour) | Confirm no SMS permissions/components in merged manifest; default-SMS offer absent/`UNAVAILABLE` | | | |

## Per-cell checks

- Permissions actually requested vs the notice's rationale paragraph.
- Anything leaving the device (destinations observed: SIP server, STUN,
  ntfy/distributor, Tailscale control plane, carrier for SMS/cellular) vs
  "What's sent where".
- New local stores/files vs "What's stored locally" (+ `docs/DATA-FLOW.md` §3).
- Deletion paths named in the notice actually work (Clear SIP, message
  delete, account removal leaving history, clear-storage effect).
- If the public page and repo texts diverge (e.g. hosted page not yet
  updated with SMS/screening/recording sections), record it here — the
  hosted page is the source of truth and must be updated to match
  `PRIVACY.md` before the listing relies on it.

## Sign-off

- Device executor + date:
- Release verifier + date:
- Discrepancies carried to the Play Data safety form (list):
